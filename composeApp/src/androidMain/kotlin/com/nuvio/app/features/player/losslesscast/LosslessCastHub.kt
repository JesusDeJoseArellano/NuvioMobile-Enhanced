package com.nuvio.app.features.player.losslesscast

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.features.player.TvChoice
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

/** Something to play on the TV. */
internal data class LosslessCastRequest(
    val url: String,
    val headers: Map<String, String>,
    val mimeType: String?,
    val title: String,
    val startMs: Long,
    val durationMs: Long,
    val speed: Float,
    val audioIndex: Int,
    val subtitleIndex: Int,
    val subtitleUrl: String?,
    val subtitleHeaders: Map<String, String>,
    val subtitleMimeType: String?,
)

/**
 * The connection to a TV running Lossless Caster. It outlives a single player screen, so the next
 * episode keeps playing on the TV. Everything here is called on the main thread.
 */
internal object LosslessCastHub {
    interface Observer {
        fun onTvConnected()
        fun onTvStatus(status: LosslessCastStatus)
        fun onTvReconnected(status: LosslessCastStatus?)
        /** [resumeHere] is false when the TV keeps playing or someone stopped it there. */
        fun onTvGone(resumeHere: Boolean)
    }

    private const val TAG = "LosslessCast"
    private const val STORE = "lossless_caster"
    private const val SEARCH_EVERY_MS = 10_000L
    private const val STOP_DELAY_MS = 1_200L
    private const val MAX_SUBTITLE_BYTES = 8 * 1024 * 1024

    private val main = Handler(Looper.getMainLooper())
    private val commands = Executors.newSingleThreadExecutor { Thread(it, "lossless-cast").apply { isDaemon = true } }
    private val searches = Executors.newSingleThreadExecutor { Thread(it, "lossless-cast-search").apply { isDaemon = true } }
    private val offered = ConcurrentHashMap<String, (Long) -> LosslessCastContent?>()

    private var observer: Observer? = null
    private var devices: List<LosslessCastDevice> = emptyList()
    private var client by mutableStateOf<LosslessCastClient?>(null)
    private var choice: TvChoice? = null
    private var turn = 0

    /** True when the TV streams by itself, so this phone may leave. */
    var playsWithoutPhone = false
        private set
    private val search = Runnable { searchNow() }
    private val stop = Runnable { command("cmd" to "stop") }

    val connectedName: String? get() = client?.device?.name

    fun attach(newObserver: Observer) {
        observer = newObserver
        main.removeCallbacks(stop)
        main.removeCallbacks(search)
        searchNow()
    }

    /** [leaving] a video that streams by itself lets it play on; anything else stops shortly. */
    fun detach(oldObserver: Observer, leaving: Boolean) {
        if (observer !== oldObserver) return
        observer = null
        main.removeCallbacks(search)
        if (leaving && !playsWithoutPhone) main.postDelayed(stop, STOP_DELAY_MS) // cancelled if another player opens
    }

    fun searchNow() {
        searches.execute {
            val found = runCatching { LosslessCastClient.discover(broadcastAddresses()) }.getOrDefault(emptyList())
            main.post {
                devices = found
                if (observer != null) {
                    main.removeCallbacks(search)
                    main.postDelayed(search, SEARCH_EVERY_MS)
                }
            }
        }
    }

    private fun broadcastAddresses(): List<InetAddress> =
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { runCatching { it.isUp && !it.isLoopback && !it.isPointToPoint }.getOrDefault(false) }
            .flatMap { it.interfaceAddresses.mapNotNull { address -> address.broadcast } }
            .distinct()

    // ---- choosing a TV
    /**
     * Shows the TVs, or the connected TV's options. With a choice, runs what was chosen.
     */
    fun choose(activity: Activity, newChoice: TvChoice?) {
        val connected = client
        if (connected != null && newChoice != null) {
            newChoice.onConnected()
            return
        }
        choice = newChoice
        if (connected != null) {
            AlertDialog.Builder(activity)
                .setTitle(text(Res.string.player_cast_casting_to, connected.device.name))
                .setPositiveButton(text(Res.string.player_cast_tv_stop)) { _, _ -> disconnect(stopPlayback = true) }
                .apply {
                    if (playsWithoutPhone) {
                        setNegativeButton(text(Res.string.player_cast_tv_leave)) { _, _ -> disconnect(stopPlayback = false) }
                    }
                }
                .show()
            return
        }
        searches.execute {
            val found = devices.ifEmpty {
                runCatching { LosslessCastClient.discover(broadcastAddresses()) }.getOrDefault(emptyList())
            }
            main.post { chooseFrom(activity, found) }
        }
    }

    private fun chooseFrom(activity: Activity, tvs: List<LosslessCastDevice>) {
        if (activity.isFinishing || activity.isDestroyed) return
        val current = choice
        val playHere = current?.onPlayHere
        val names = tvs.map { it.name } +
            text(Res.string.player_cast_tv_address) +
            text(Res.string.player_cast_tv_search_again) +
            listOfNotNull(playHere?.let { text(Res.string.player_cast_play_here) })
        val title = when {
            tvs.isEmpty() -> Res.string.player_cast_tv_none
            playHere != null -> Res.string.player_cast_where
            else -> Res.string.player_cast
        }
        AlertDialog.Builder(activity)
            .setTitle(text(title))
            .setItems(names.toTypedArray()) { _, which ->
                when {
                    which < tvs.size -> connect(activity, tvs[which].host, tvs[which].id)
                    which == tvs.size -> ask(
                        activity,
                        Res.string.player_cast_tv_address_hint,
                        InputType.TYPE_CLASS_PHONE,
                    ) { connect(activity, it, null) }
                    which == tvs.size + 1 -> startOver(activity)
                    else -> {
                        choice = null
                        playHere?.invoke()
                    }
                }
            }
            .setOnCancelListener {
                choice = null
                current?.onCancel?.invoke()
            }
            .show()
    }

    private fun startOver(activity: Activity) {
        devices = emptyList()
        choose(activity, choice)
    }

    /** Nothing came of it. Someone who waits for an answer gets the list again. */
    private fun giveUp(activity: Activity) {
        if (choice?.onCancel != null) startOver(activity) else choice = null
    }

    private fun ask(activity: Activity, title: StringResource, type: Int, onAnswer: (String) -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val field = EditText(activity).apply { inputType = type; setSingleLine() }
        val margin = (24 * activity.resources.displayMetrics.density).toInt()
        val box = FrameLayout(activity).apply { setPadding(margin, margin / 3, margin, 0); addView(field) }
        AlertDialog.Builder(activity)
            .setTitle(text(title))
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val answer = field.text.toString().trim()
                if (answer.isEmpty()) giveUp(activity) else onAnswer(answer)
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> giveUp(activity) }
            .setOnCancelListener { giveUp(activity) }
            .show()
        field.requestFocus()
    }

    private fun connect(activity: Activity, host: String, id: String?, typed: String? = null) {
        val app = activity.applicationContext
        val mine = ++turn
        val code = typed ?: id?.let { store(app).getString(it, null) }.orEmpty()
        commands.execute {
            val result = runCatching { LosslessCastClient.connect(host, code, ::content) }
            main.post {
                val made = result.getOrNull()
                if (mine != turn) {
                    made?.close()
                    return@post
                }
                if (made != null) {
                    if (typed != null) store(app).edit().putString(made.device.id, typed).apply()
                    InAppLogger.info(TAG, "connected to TV app")
                    made.listener = listenerFor(made)
                    client = made
                    observer?.onTvConnected()
                    val chosen = choice
                    choice = null
                    chosen?.onConnected?.invoke()
                    return@post
                }
                when (val problem = result.exceptionOrNull()) {
                    is LosslessCastCodeException -> {
                        // A code saved under another address is worth trying before asking.
                        val saved = store(app).getString(problem.deviceId, null)
                        if (typed == null && saved != null && saved != code) {
                            connect(activity, host, problem.deviceId)
                        } else {
                            ask(
                                activity,
                                if (typed == null) Res.string.player_cast_tv_code else Res.string.player_cast_tv_code_wrong,
                                InputType.TYPE_CLASS_NUMBER,
                            ) { answer -> connect(activity, host, problem.deviceId, answer.filter(Char::isDigit)) }
                        }
                    }
                    is LosslessCastException -> failed(
                        activity,
                        when (problem.reason) {
                            LosslessCastException.Reason.Unreachable -> Res.string.player_cast_tv_unreachable
                            LosslessCastException.Reason.Locked -> Res.string.player_cast_tv_locked
                            LosslessCastException.Reason.Outdated -> Res.string.player_cast_tv_outdated
                        },
                    )
                    else -> failed(activity, Res.string.player_cast_tv_unreachable)
                }
            }
        }
    }

    private fun failed(activity: Activity, why: StringResource) {
        toast(activity.applicationContext, why)
        giveUp(activity)
    }

    private fun listenerFor(made: LosslessCastClient) = object : LosslessCastListener {
        private fun ifCurrent(block: () -> Unit) {
            main.post { if (client === made) block() }
        }

        override fun onStatus(status: LosslessCastStatus) = ifCurrent { observer?.onTvStatus(status) }

        override fun onReconnected(status: LosslessCastStatus?) = ifCurrent { observer?.onTvReconnected(status) }

        override fun onClosed() = ifCurrent {
            client = null
            offered.clear()
            observer?.onTvGone(resumeHere = !playsWithoutPhone)
        }
    }

    fun disconnect(stopPlayback: Boolean, resumeHere: Boolean = stopPlayback) {
        val old = client ?: return
        turn++
        client = null
        old.listener = null
        commands.execute {
            if (stopPlayback) old.send("cmd" to "stop")
            old.close()
            offered.clear()
        }
        observer?.onTvGone(resumeHere = resumeHere)
    }

    // ---- playing
    /** Starts playback and returns the name the TV will use for it in its reports. */
    fun load(context: Context, request: LosslessCastRequest): String {
        val app = context.applicationContext
        val key = "/" + UUID.randomUUID() + extensionOf(request.url)
        val target = client
        val direct = !isLocal(request.url)
        playsWithoutPhone = direct
        commands.execute {
            offered.clear()
            if (!direct) offered[key] = { position -> openLocal(app, request.url, request.headers, position) }
            val subtitle = request.subtitleUrl?.let { url ->
                runCatching { readAll(app, url, request.subtitleHeaders) }
                    .onFailure { InAppLogger.warn(TAG, "subtitle could not be read for the TV") }
                    .getOrNull()
            }
            val subtitleKey = if (subtitle != null) "/" + UUID.randomUUID() + ".sub" else ""
            if (subtitle != null) {
                offered[subtitleKey] = { position ->
                    val from = position.coerceIn(0L, subtitle.size.toLong()).toInt()
                    LosslessCastContent(
                        subtitle.size.toLong(),
                        ByteArrayInputStream(subtitle, from, subtitle.size - from),
                    )
                }
            }
            val fields = mutableListOf<Pair<String, Any>>(
                "cmd" to "load",
                "key" to key,
                "title" to request.title,
                "start" to request.startMs,
                "live" to 0,
                "offset" to 0,
                "duration" to request.durationMs,
                "fps" to 0,
                "how" to if (direct) "Original stream, untouched" else "Original file, untouched",
                "previous" to 0,
                "next" to 0,
                "rate" to request.speed,
                "audio" to request.audioIndex,
                "text" to if (subtitle != null) -1 else request.subtitleIndex,
                "sub" to subtitleKey,
            )
            request.mimeType?.let { fields += "mime" to it }
            if (subtitle != null) request.subtitleMimeType?.let { fields += "submime" to it }
            if (direct) {
                fields += "url" to request.url
                fields += "headers" to LosslessCastWire.text(request.headers.toList())
            }
            target?.send(*fields.toTypedArray())
        }
        return key
    }

    fun command(vararg pairs: Pair<String, Any>) {
        val target = client ?: return
        commands.execute { target.send(*pairs) }
    }

    private fun content(key: String, position: Long): LosslessCastContent? = offered[key]?.invoke(position)

    // ---- files and addresses only this phone can reach
    fun isLocal(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return true
        return when (uri.scheme?.lowercase()) {
            "http", "https" -> isLoopback(uri.host)
            else -> true
        }
    }

    /** Playlists on this phone point at further local addresses, which the TV can't follow. */
    fun canPlay(url: String, mimeType: String?): Boolean {
        val scheme = runCatching { Uri.parse(url).scheme?.lowercase() }.getOrNull()
        if (!isLocal(url)) return true
        if (mimeType == "application/x-mpegURL" || mimeType == "application/dash+xml") return false
        return scheme == null || scheme in setOf("file", "content", "http", "https")
    }

    private fun isLoopback(host: String?): Boolean =
        host.isNullOrEmpty() || host.lowercase().trim('[', ']').let {
            it == "localhost" || it.startsWith("127.") || it == "0.0.0.0" || it == "::1"
        }

    private fun openLocal(
        context: Context,
        url: String,
        headers: Map<String, String>,
        position: Long,
    ): LosslessCastContent? {
        val uri = Uri.parse(url)
        return when (uri.scheme?.lowercase()) {
            null, "file" -> {
                val file = File(uri.path ?: url)
                openFile(FileInputStream(file), file.length(), position)
            }
            "content" -> {
                val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r") ?: return null
                if (descriptor.length < 0) {
                    descriptor.close()
                    return null
                }
                val input = descriptor.createInputStream()
                skipFully(input, position)
                LosslessCastContent(descriptor.length, input)
            }
            else -> openHttp(url, headers, position)
        }
    }

    private fun openFile(input: FileInputStream, size: Long, position: Long): LosslessCastContent {
        try {
            input.channel.position(position)
        } catch (e: IOException) {
            input.close()
            throw e
        }
        return LosslessCastContent(size, input)
    }

    private fun openHttp(url: String, headers: Map<String, String>, position: Long): LosslessCastContent? {
        val connection = URL(url).openConnection() as HttpURLConnection
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        connection.setRequestProperty("Range", "bytes=$position-")
        connection.setRequestProperty("Accept-Encoding", "identity")
        connection.connectTimeout = 15_000
        connection.readTimeout = 60_000
        val size = when (connection.responseCode) {
            HttpURLConnection.HTTP_PARTIAL ->
                connection.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
            HttpURLConnection.HTTP_OK ->
                connection.getHeaderField("Content-Length")?.toLongOrNull()?.takeIf { position == 0L }
            else -> null
        }
        if (size == null) {
            connection.disconnect()
            return null
        }
        return LosslessCastContent(size, connection.inputStream)
    }

    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped > 0) {
                left -= skipped
            } else if (input.read() < 0) {
                return
            } else {
                left--
            }
        }
    }

    private fun readAll(context: Context, url: String, headers: Map<String, String>): ByteArray {
        val uri = Uri.parse(url)
        val input = when (uri.scheme?.lowercase()) {
            "http", "https" -> (URL(url).openConnection() as HttpURLConnection).run {
                headers.forEach { (name, value) -> setRequestProperty(name, value) }
                connectTimeout = 10_000
                readTimeout = 10_000
                if (responseCode !in 200..299) throw IOException("HTTP $responseCode")
                inputStream
            }
            null, "file" -> FileInputStream(File(uri.path ?: url))
            else -> context.contentResolver.openInputStream(uri) ?: throw IOException("No content")
        }
        return input.use {
            val bytes = it.readBytes()
            if (bytes.size > MAX_SUBTITLE_BYTES) throw IOException("Too large")
            bytes
        }
    }

    private fun extensionOf(url: String): String =
        url.substringBefore('?').substringBefore('#').substringAfterLast('/').substringAfterLast('.', "")
            .takeIf { it.length in 2..5 && it.all(Char::isLetterOrDigit) }?.let { ".$it" }.orEmpty()

    // ---- small things
    private fun store(context: Context) = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)

    private fun text(resource: StringResource, vararg args: Any): String =
        runBlocking { getString(resource, *args) }

    private fun toast(context: Context, resource: StringResource) =
        Toast.makeText(context, text(resource), Toast.LENGTH_LONG).show()
}

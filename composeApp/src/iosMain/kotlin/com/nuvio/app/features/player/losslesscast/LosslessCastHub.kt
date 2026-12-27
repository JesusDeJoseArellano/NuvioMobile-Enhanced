@file:OptIn(ExperimentalForeignApi::class)

package com.nuvio.app.features.player.losslesscast

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.features.player.TvChoice
import kotlin.concurrent.Volatile
import kotlin.coroutines.resume
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSData
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLSession
import platform.Foundation.NSUUID
import platform.Foundation.NSUserDefaults
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.setValue
import platform.UIKit.UIAlertAction
import platform.UIKit.UIAlertActionStyleCancel
import platform.UIKit.UIAlertActionStyleDefault
import platform.UIKit.UIAlertController
import platform.UIKit.UIAlertControllerStyleAlert
import platform.UIKit.UIApplication
import platform.UIKit.UIKeyboardTypeDecimalPad
import platform.UIKit.UIKeyboardTypeNumberPad
import platform.UIKit.UITextField
import platform.UIKit.UIViewController
import platform.posix.memcpy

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

/** A video waiting on the TV. [id] is the episode, [key] the name the TV reports it by. */
internal data class LosslessCastQueued(val id: String, val key: String, val request: LosslessCastRequest)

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
    private const val CODES = "lossless_caster_codes"
    private const val STOP_DELAY_MS = 1_200L
    private const val MAX_SUBTITLE_BYTES = 8 * 1024 * 1024

    private val scope: CoroutineScope = MainScope()
    private var observer: Observer? = null
    private var client by mutableStateOf<LosslessCastClient?>(null)
    private var choice: TvChoice? = null
    private var known: List<LosslessCastDevice> = emptyList()
    private var looking: Job? = null
    private var turn = 0
    private var stopLater: Job? = null
    private var loading: Job? = null

    // Read from the threads that serve the TV. Replaced as a whole, never changed in place.
    @Volatile private var offered: Map<String, (Long) -> LosslessCastContent?> = emptyMap()

    /** True when the TV streams by itself, so this phone may leave. */
    var playsWithoutPhone = false
        private set

    val connectedName: String? get() = client?.device?.name

    /** What the TV plays next, in order. */
    var queued: List<LosslessCastQueued> = emptyList()
        private set

    /** The queued video that the TV went on to, until the player screen for it takes over. */
    var movedTo: Pair<LosslessCastQueued, LosslessCastStatus>? = null

    val canQueue: Boolean get() = playsWithoutPhone && (client?.version ?: 0) >= LosslessCastClient.QUEUE_VERSION

    fun attach(newObserver: Observer) {
        observer = newObserver
        stopLater?.cancel()
    }

    /** [leaving] a video that streams by itself lets it play on; anything else stops shortly. */
    fun detach(oldObserver: Observer, leaving: Boolean) {
        if (observer !== oldObserver) return
        observer = null
        if (!leaving || playsWithoutPhone) return
        stopLater = scope.launch { // cancelled if another player opens
            delay(STOP_DELAY_MS)
            loading?.cancel()
            command("cmd" to "stop")
        }
    }

    // ---- choosing a TV
    /**
     * Shows the TVs, or the connected TV's options. With a choice, runs what was chosen.
     */
    fun choose(newChoice: TvChoice?) {
        if (client != null && newChoice != null) {
            newChoice.onConnected()
            return
        }
        choice = newChoice
        scope.launch {
            val connected = client
            if (connected == null) {
                chooseTv()
                return@launch
            }
            present(
                title = getString(Res.string.player_cast_casting_to, connected.device.name),
                message = null,
                buttons = listOfNotNull(
                    getString(Res.string.player_cast_tv_stop) to { disconnect(stopPlayback = true) },
                    if (playsWithoutPhone) {
                        getString(Res.string.player_cast_tv_leave) to { disconnect(stopPlayback = false) }
                    } else {
                        null
                    },
                ),
            )
        }
    }

    /** Fills the list ahead of time. */
    fun lookForTvs() {
        if (client != null || looking?.isActive == true) return
        looking = scope.launch { known = findTvs() }
    }

    private suspend fun findTvs(): List<LosslessCastDevice> {
        val finder = LosslessCastFinder {}
        finder.start()
        for (step in 1..12) { // up to three seconds, less once a TV has answered
            delay(250L)
            if (step >= 4 && finder.devices.isNotEmpty()) break
        }
        return finder.devices.also { finder.stop() }
    }

    private suspend fun chooseTv(problem: StringResource? = null) {
        looking?.join()
        if (known.isEmpty()) known = findTvs()
        val tvs = known
        val current = choice
        val message = problem ?: Res.string.player_cast_tv_none.takeIf { tvs.isEmpty() }
        present(
            title = getString(if (current?.onPlayHere != null) Res.string.player_cast_where else Res.string.player_cast),
            message = message?.let { getString(it) },
            buttons = tvs.map { tv -> tv.name to { connect(tv.host) } } +
                listOfNotNull(
                    current?.onPlayHere?.let { playHere ->
                        getString(Res.string.player_cast_play_here) to {
                            choice = null
                            playHere()
                        }
                    },
                ) +
                (getString(Res.string.player_cast_tv_address) to { askForAddress() }) +
                (getString(Res.string.player_cast_tv_search_again) to { startOver() }),
            onClose = {
                choice = null
                current?.onCancel?.invoke()
            },
        )
    }

    /** Back to the list, after a new search. */
    private fun startOver(problem: StringResource? = null) {
        known = emptyList()
        scope.launch { chooseTv(problem) }
    }

    /** Nothing came of it. Someone who waits for an answer gets the list again. */
    private fun giveUp(problem: StringResource? = null) {
        if (choice?.onCancel != null) {
            startOver(problem)
        } else {
            choice = null
            known = emptyList()
            if (problem != null) scope.launch { say(problem) }
        }
    }

    private fun askForAddress() {
        scope.launch {
            ask(getString(Res.string.player_cast_tv_address_hint), UIKeyboardTypeDecimalPad) {
                connect(it.replace(',', '.')) // the number pad types a comma in many languages
            }
        }
    }

    private fun connect(host: String, code: String = "", typed: Boolean = false) {
        val mine = ++turn
        scope.launch {
            lateinit var made: LosslessCastClient
            fun ifCurrent(block: () -> Unit) {
                scope.launch { if (client === made) block() }
            }
            made = LosslessCastClient(
                sockets = PosixSockets,
                context = Dispatchers.IO,
                content = { key, position -> offered[key]?.invoke(position) },
                onStatus = { status -> ifCurrent { observer?.onTvStatus(status) } },
                onReconnected = { status -> ifCurrent { observer?.onTvReconnected(status) } },
                onClosed = {
                    ifCurrent {
                        client = null
                        queued = emptyList()
                        offered = emptyMap()
                        observer?.onTvGone(resumeHere = !playsWithoutPhone)
                    }
                },
            )
            try {
                withContext(Dispatchers.IO) { connectPatiently(made, host, code) }
                if (mine != turn) {
                    made.close()
                    return@launch
                }
                if (typed) rememberCode(made.device.id, code)
                InAppLogger.info(TAG, "connected to TV app")
                client = made
                observer?.onTvConnected()
                val chosen = choice
                choice = null
                chosen?.onConnected?.invoke()
            } catch (needed: LosslessCastCodeException) {
                if (mine != turn) return@launch
                val saved = savedCode(needed.deviceId)
                if (!typed && saved != null && saved != code) {
                    connect(host, saved)
                    return@launch
                }
                val title = if (typed) Res.string.player_cast_tv_code_wrong else Res.string.player_cast_tv_code
                ask(getString(title), UIKeyboardTypeNumberPad) { answer ->
                    connect(host, answer.filter { it in '0'..'9' }, typed = true)
                }
            } catch (problem: LosslessCastException) {
                if (mine != turn) return@launch
                giveUp(
                    when (problem.reason) {
                        LosslessCastException.Reason.Unreachable -> Res.string.player_cast_tv_unreachable
                        LosslessCastException.Reason.Locked -> Res.string.player_cast_tv_locked
                        LosslessCastException.Reason.Outdated -> Res.string.player_cast_tv_outdated
                    },
                )
            }
        }
    }

    /** The first attempt fails at once while iOS is still asking about local network access. */
    private suspend fun connectPatiently(made: LosslessCastClient, host: String, code: String) {
        var attempt = 1
        while (true) {
            try {
                made.connect(host, code)
                return
            } catch (problem: LosslessCastException) {
                if (problem.reason != LosslessCastException.Reason.Unreachable || attempt++ >= 5) throw problem
                delay(1_500L)
            }
        }
    }

    fun disconnect(stopPlayback: Boolean, resumeHere: Boolean = stopPlayback) {
        val old = client ?: return
        turn++
        client = null
        queued = emptyList()
        movedTo = null
        loading?.cancel()
        if (stopPlayback) old.send("cmd" to "stop")
        old.close()
        offered = emptyMap()
        observer?.onTvGone(resumeHere)
    }

    // ---- playing
    /** Starts playback and returns the name the TV will use for it in its reports. */
    fun load(request: LosslessCastRequest, keepQueue: Boolean = false): String {
        val waiting = if (keepQueue) queued else emptyList()
        queued = emptyList()
        movedTo = null
        val key = "/" + NSUUID().UUIDString + extensionOf(request.url)
        val direct = !isLocal(request.url)
        playsWithoutPhone = direct
        loading?.cancel()
        loading = scope.launch {
            val subtitle = request.subtitleUrl?.let { fetch(it, request.subtitleHeaders) }
            if (request.subtitleUrl != null && subtitle == null) {
                InAppLogger.warn(TAG, "subtitle could not be read for the TV")
            }
            val subtitleKey = if (subtitle != null) "/" + NSUUID().UUIDString + ".sub" else ""
            offered = buildMap {
                if (!direct) put(key) { position -> openLocalContent(request.url, request.headers, position) }
                if (subtitle != null) put(subtitleKey) { position -> BytesContent(subtitle, position) }
            }
            sendVideo("load", key, request, direct, subtitleKey)
            waiting.forEach(::enqueue) // a new video empties the TV's queue
        }
        return key
    }

    private fun sendVideo(cmd: String, key: String, request: LosslessCastRequest, direct: Boolean, subtitleKey: String) {
        val fields = mutableListOf<Pair<String, Any>>(
            "cmd" to cmd,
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
            "text" to if (subtitleKey.isNotEmpty()) -1 else request.subtitleIndex,
            "sub" to subtitleKey,
        )
        request.mimeType?.let { fields += "mime" to it }
        if (subtitleKey.isNotEmpty()) request.subtitleMimeType?.let { fields += "submime" to it }
        if (direct) {
            fields += "url" to request.url
            fields += "headers" to LosslessCastWire.text(request.headers.toList())
        }
        command(*fields.toTypedArray())
    }

    /** Tells the TV what comes next. What it already has stays as it is. */
    fun setQueue(items: List<Pair<String, LosslessCastRequest>>) {
        if (!canQueue) return
        if (queued.map { it.id } != items.take(queued.size).map { it.first }) {
            queued = emptyList()
            command("cmd" to "unqueue")
        }
        items.drop(queued.size).forEach { (id, request) ->
            enqueue(LosslessCastQueued(id, "/" + NSUUID().UUIDString + extensionOf(request.url), request))
        }
    }

    private fun enqueue(item: LosslessCastQueued) {
        queued = queued + item
        sendVideo("queue", item.key, item.request, direct = true, subtitleKey = "")
    }

    /** The screen for a video that the TV started by itself: what came before it in the queue is over. */
    fun adopt(url: String): Pair<LosslessCastQueued, LosslessCastStatus>? {
        val moved = movedTo?.takeIf { it.first.request.url == url } ?: return null
        movedTo = null
        queued = queued.drop(queued.indexOfFirst { it.key == moved.first.key } + 1)
        return moved
    }

    fun command(vararg pairs: Pair<String, Any>) {
        client?.send(*pairs)
    }

    // ---- files and addresses only this phone can reach
    fun isLocal(url: String): Boolean {
        val scheme = url.substringBefore("://", "").lowercase()
        if (scheme != "http" && scheme != "https") return true
        val authority = url.substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@').lowercase()
        val host = if (authority.startsWith("[")) {
            authority.substringBefore(']').removePrefix("[")
        } else {
            authority.substringBefore(':')
        }
        return host.isEmpty() || host == "localhost" || host.startsWith("127.") || host == "0.0.0.0" || host == "::1"
    }

    /** Playlists on this phone point at further local addresses, which the TV can't follow. */
    fun canPlay(url: String, mimeType: String?): Boolean =
        !isLocal(url) || mimeType == null && (url.startsWith("http://", ignoreCase = true) || localPath(url) != null)

    private suspend fun fetch(url: String, headers: Map<String, String>): ByteArray? {
        if (localPath(url) != null) {
            return withContext(Dispatchers.IO) {
                val file = openLocalContent(url, emptyMap(), 0L) ?: return@withContext null
                try {
                    if (file.size > MAX_SUBTITLE_BYTES) return@withContext null
                    val bytes = ByteArray(file.size.toInt())
                    val buffer = ByteArray(64 * 1024)
                    var size = 0
                    while (size < bytes.size) {
                        val count = file.read(buffer)
                        if (count <= 0) break
                        buffer.copyInto(bytes, size, 0, minOf(count, bytes.size - size))
                        size += count
                    }
                    bytes
                } finally {
                    file.close()
                }
            }
        }
        val address = NSURL.URLWithString(url) ?: return null
        val request = NSMutableURLRequest(uRL = address)
        request.setTimeoutInterval(10.0)
        headers.forEach { (name, value) -> request.setValue(value, forHTTPHeaderField = name) }
        return suspendCancellableCoroutine { waiting ->
            val task = NSURLSession.sharedSession.dataTaskWithRequest(request) { data, response, _ ->
                val status = (response as? NSHTTPURLResponse)?.statusCode ?: 0L
                waiting.resume(data?.takeIf { status in 200L..299L && it.length <= MAX_SUBTITLE_BYTES.toULong() }?.toBytes())
            }
            waiting.invokeOnCancellation { task.cancel() }
            task.resume()
        }
    }

    private fun NSData.toBytes(): ByteArray {
        val result = ByteArray(length.toInt())
        if (result.isNotEmpty()) result.usePinned { memcpy(it.addressOf(0), bytes, length.convert()) }
        return result
    }

    private fun extensionOf(url: String): String =
        url.substringBefore('?').substringBefore('#').substringAfterLast('/').substringAfterLast('.', "")
            .takeIf { it.length in 2..5 && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' } }
            ?.let { ".$it" }.orEmpty()

    // ---- pairing codes
    private fun savedCode(id: String): String? =
        NSUserDefaults.standardUserDefaults.dictionaryForKey(CODES)?.get(id) as? String

    private fun rememberCode(id: String, code: String) {
        val codes = NSUserDefaults.standardUserDefaults.dictionaryForKey(CODES).orEmpty() + (id to code)
        NSUserDefaults.standardUserDefaults.setObject(codes, forKey = CODES)
    }

    // ---- alerts
    suspend fun say(message: StringResource) =
        present(title = getString(Res.string.player_cast), message = getString(message), buttons = emptyList())

    private fun present(title: String, message: String?, buttons: List<Pair<String, () -> Unit>>, onClose: () -> Unit = {}) {
        val alert = UIAlertController.alertControllerWithTitle(title, message, UIAlertControllerStyleAlert)
        buttons.forEach { (name, action) ->
            alert.addAction(UIAlertAction.actionWithTitle(name, UIAlertActionStyleDefault) { action() })
        }
        scope.launch {
            val close = if (buttons.isEmpty()) Res.string.action_ok else Res.string.action_cancel
            alert.addAction(UIAlertAction.actionWithTitle(getString(close), UIAlertActionStyleCancel) { onClose() })
            topViewController()?.presentViewController(alert, animated = true, completion = null)
        }
    }

    private suspend fun ask(title: String, keyboard: Long, onAnswer: (String) -> Unit) {
        val alert = UIAlertController.alertControllerWithTitle(title, null, UIAlertControllerStyleAlert)
        alert.addTextFieldWithConfigurationHandler { field -> field?.keyboardType = keyboard }
        alert.addAction(UIAlertAction.actionWithTitle(getString(Res.string.action_cancel), UIAlertActionStyleCancel) { giveUp() })
        alert.addAction(
            UIAlertAction.actionWithTitle(getString(Res.string.action_ok), UIAlertActionStyleDefault) {
                val text = (alert.textFields?.firstOrNull() as? UITextField)?.text?.trim().orEmpty()
                if (text.isNotEmpty()) onAnswer(text) else giveUp()
            },
        )
        topViewController()?.presentViewController(alert, animated = true, completion = null)
    }

    private fun topViewController(): UIViewController? {
        var controller = UIApplication.sharedApplication.keyWindow?.rootViewController
        while (true) {
            val next = controller?.presentedViewController ?: return controller
            if (next.isBeingDismissed()) return controller
            controller = next
        }
    }
}

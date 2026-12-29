@file:OptIn(ExperimentalForeignApi::class)

package com.nuvio.app.features.player.losslesscast

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.features.player.TvChoice
import com.nuvio.app.features.watchprogress.TvWatchJournal
import com.nuvio.app.features.watchprogress.TvWatchedRow
import kotlin.concurrent.Volatile
import kotlin.coroutines.resume
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLSession
import platform.Foundation.NSUUID
import platform.Foundation.NSUserDefaults
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.setValue
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIAlertAction
import platform.UIKit.UIAlertActionStyleCancel
import platform.UIKit.UIAlertActionStyleDefault
import platform.UIKit.UIAlertController
import platform.UIKit.UIAlertControllerStyleAlert
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIKeyboardTypeDecimalPad
import platform.UIKit.UIKeyboardTypeNumberPad
import platform.UIKit.UITextField
import platform.UIKit.UIViewController
import platform.UIKit.popoverPresentationController
import platform.CoreCrypto.CC_SHA256
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.posix.memcpy
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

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
    /** Asked for when the video is sent, because it can change until then. */
    val extras: () -> List<Pair<String, Any>> = { emptyList() },
    /** True when the TV can fetch the subtitle by itself. */
    val subtitleOnline: Boolean = false,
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
    private const val LAST_TV = "lossless_caster_last_tv"
    private const val LAST_ADDRESS = "lossless_caster_last_address"
    private const val SAVED_TV_LIMIT_MS = 3_000L
    private const val HEARD = "lossless_caster_heard"
    private const val APPLIED = "lossless_caster_applied"
    private const val LOST_AGAIN_MS = 4_000L
    private const val STOP_DELAY_MS = 1_200L

    /** The version of the TV app that comes with this app. */
    private const val APP_VERSION = 8
    private const val APP_FILE = "files/LosslessCasterTV.apk"
    private val REST_AFTER_DISCONNECT = 15.minutes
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

    /** After someone disconnects, the TV isn't connected by itself again for a while. */
    private var restUntil: TimeMark? = null
    private var updateOffered = false
    private var isStarted = false
    private var readingLog: Job? = null
    private var heardAt = 0L
    private var awaitsReport = false
    @Volatile private var isWatched = true
    @Volatile private var appUpdate: Pair<String, ByteArray>? = null

    /** What the TV said there is to choose from. */
    var tracks: LosslessCastTracks? = null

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

    val tvHasLog: Boolean get() = (client?.version ?: 0) >= LosslessCastClient.JOURNAL_VERSION

    /** Called when the app starts. Asks the TV what was watched whenever someone comes back to this app. */
    fun start() {
        if (isStarted) return
        isStarted = true
        val center = NSNotificationCenter.defaultCenter
        center.addObserverForName(UIApplicationDidBecomeActiveNotification, null, NSOperationQueue.mainQueue) { _ ->
            isWatched = true
            readLog()
        }
        center.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, NSOperationQueue.mainQueue) { _ ->
            isWatched = false
        }
    }

    private fun nowMs(): Long = (NSDate().timeIntervalSince1970 * 1_000.0).toLong()

    /** This phone follows the TV itself up to now, so the TV's log has nothing to add. */
    fun heard() {
        val now = nowMs()
        if (now - heardAt < 5_000L) return
        heardAt = now
        NSUserDefaults.standardUserDefaults.setDouble(now.toDouble(), forKey = HEARD)
    }

    /** [again] takes what was taken before once more, after a player here wrote down an older position. */
    private fun readLog(again: Boolean = false) {
        if (readingLog?.isActive == true && !again) return
        val tv = savedTv() ?: return
        val code = savedCode(tv.id) ?: return
        readingLog = scope.launch {
            if (again) delay(LOST_AGAIN_MS)
            var rows: List<LosslessCastWatched>? = null
            for (attempt in 1..4) { // Wi-Fi may still be waking up
                rows = withContext(Dispatchers.IO) { LosslessCastClient.readJournal(PosixSockets, tv.host, code) }
                if (rows != null) break
                delay(2_000L)
            }
            val now = nowMs()
            val found = rows?.map { TvWatchedRow(it.track, it.positionMs, it.durationMs, it.ended, now - it.ageMs) }
                ?.takeIf { it.isNotEmpty() } ?: return@launch
            val defaults = NSUserDefaults.standardUserDefaults
            val heard = defaults.doubleForKey(HEARD).toLong()
            val applied = if (again) 0L else defaults.doubleForKey(APPLIED).toLong()
            // Nothing from before this phone knew about the log.
            TvWatchJournal.apply(found, maxOf(heard, applied))
            defaults.setDouble(found.maxOf { it.watchedAtMs }.toDouble(), forKey = APPLIED)
        }
    }

    val tvSkipsParts: Boolean get() = (client?.version ?: 0) >= LosslessCastClient.SKIPS_VERSION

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
                    if (connected.version < APP_VERSION) {
                        getString(Res.string.player_cast_tv_update) to { updateTvApp() }
                    } else {
                        null
                    },
                    getString(Res.string.player_cast_tv_stop) to { disconnect(stopPlayback = true) },
                    if (playsWithoutPhone) {
                        getString(Res.string.player_cast_tv_leave) to { disconnect(stopPlayback = false) }
                    } else {
                        null
                    },
                    getString(Res.string.player_cast_tv_report) to { askForReport() },
                ),
            )
        }
    }

    // ---- when something goes wrong
    private fun askForReport() {
        awaitsReport = true
        if (tvHasLog) command("cmd" to "report")
        scope.launch {
            delay(3_000L)
            shareReport("The TV did not answer")
        }
    }

    private fun shareReport(tvReport: String) {
        if (!awaitsReport) return
        awaitsReport = false
        val phone = InAppLogger.dump().lines().filterNot { "http://" in it || "https://" in it }.takeLast(300)
        val text = "Nuvio casting report\nTV app version: ${client?.version}\n\n--- TV\n$tvReport\n\n--- Phone\n" +
            phone.joinToString("\n")
        val sheet = UIActivityViewController(activityItems = listOf(text), applicationActivities = null)
        val top = topViewController() ?: return
        sheet.popoverPresentationController?.sourceView = top.view
        top.presentViewController(sheet, animated = true, completion = null)
    }

    /** Fills the list ahead of time. */
    fun lookForTvs() {
        if (client != null || looking?.isActive == true) return
        looking = scope.launch { findKnown() }
    }

    private suspend fun findKnown() {
        known = findTvs()
        if (client == null) connectToLastTv()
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
        if (known.isEmpty()) findKnown()
        if (client != null) return // the TV from last time was there, which counts as the choice
        // Some networks keep TVs from being found. The one from last time stays in the list anyway.
        val tvs = known + listOfNotNull(savedTv()?.takeIf { saved -> known.none { it.name == saved.name || it.host == saved.host } })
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
            val before = NSUserDefaults.standardUserDefaults.stringForKey(LAST_ADDRESS).orEmpty()
            ask(getString(Res.string.player_cast_tv_address_hint), UIKeyboardTypeDecimalPad, before) {
                val address = it.replace(',', '.') // the number pad types a comma in many languages
                NSUserDefaults.standardUserDefaults.setObject(address, forKey = LAST_ADDRESS)
                connect(address)
            }
        }
    }

    private fun makeClient(): LosslessCastClient {
        lateinit var made: LosslessCastClient
        fun ifCurrent(block: () -> Unit) {
            scope.launch { if (client === made) block() }
        }
        made = LosslessCastClient(
            sockets = PosixSockets,
            context = Dispatchers.IO,
            content = { key, position ->
                val update = appUpdate?.takeIf { it.first == key }
                if (update != null) BytesContent(update.second, position) else offered[key]?.invoke(position)
            },
            onStatus = { status -> ifCurrent { observer?.onTvStatus(status) } },
            onReconnected = { status -> ifCurrent { observer?.onTvReconnected(status) } },
            onClosed = {
                ifCurrent {
                    client = null
                    queued = emptyList()
                    offered = emptyMap()
                    observer?.onTvGone(resumeHere = !playsWithoutPhone)
                    readLog(again = true)
                }
            },
            onTracks = { report -> ifCurrent { tracks = report } },
            onReport = { text -> ifCurrent { shareReport(text) } },
            isWatched = { isWatched },
        )
        return made
    }

    private fun accept(made: LosslessCastClient) {
        InAppLogger.info(TAG, "connected to TV app version=${made.version}")
        client = made
        tracks = null
        restUntil = null
        rememberTv(made)
        observer?.onTvConnected()
        val chosen = choice
        choice = null
        if (chosen != null) chosen.onConnected() else offerUpdateOnce()
    }

    private fun connect(host: String, code: String = "", typed: Boolean = false) {
        val mine = ++turn
        scope.launch {
            val made = makeClient()
            try {
                withContext(Dispatchers.IO) { connectPatiently(made, host, code) }
                if (mine != turn) {
                    made.close()
                    return@launch
                }
                if (typed) rememberCode(made.device.id, code)
                accept(made)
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
                        LosslessCastException.Reason.Locked -> Res.string.player_cast_tv_locked
                        LosslessCastException.Reason.Outdated -> Res.string.player_cast_tv_outdated
                        else -> Res.string.player_cast_tv_unreachable
                    },
                )
            }
        }
    }

    // ---- the TV used last time
    private fun rememberTv(made: LosslessCastClient) {
        NSUserDefaults.standardUserDefaults.setObject(
            mapOf("id" to made.device.id, "name" to made.device.name, "version" to made.version.toString(), "host" to made.device.host),
            forKey = LAST_TV,
        )
    }

    private fun savedTv(): LosslessCastDevice? {
        val last = NSUserDefaults.standardUserDefaults.dictionaryForKey(LAST_TV) ?: return null
        val host = (last["host"] as? String)?.takeIf { it.isNotEmpty() } ?: return null
        return LosslessCastDevice(last["id"] as? String ?: "", last["name"] as? String ?: host, host)
    }

    /** Connects without a question when the TV from last time is there and no other device uses it. */
    private suspend fun connectToLastTv() {
        val last = NSUserDefaults.standardUserDefaults.dictionaryForKey(LAST_TV) ?: return
        val id = last["id"] as? String ?: return
        val code = savedCode(id) ?: return
        val version = (last["version"] as? String)?.toIntOrNull() ?: 0
        if (version < LosslessCastClient.AUTO_VERSION || restUntil?.hasPassedNow() == false) return
        val tv = known.firstOrNull { it.name == last["name"] } ?: savedTv() ?: return
        val mine = ++turn
        val made = makeClient()
        val attempt = scope.async(Dispatchers.IO) {
            try {
                made.connect(tv.host, code, auto = true)
                true
            } catch (_: LosslessCastException) {
                false
            } catch (_: LosslessCastCodeException) {
                false
            }
        }
        // A TV that is off doesn't answer at all, and the list shouldn't wait for that.
        val connected = withTimeoutOrNull(SAVED_TV_LIMIT_MS) { attempt.await() }
        if (connected == null) scope.launch { if (attempt.await()) made.close() }
        if (connected != true) return
        if (mine == turn && client == null && made.device.id == id) accept(made) else made.close()
    }

    /** The first attempt fails at once while iOS is still asking about local network access. */
    private suspend fun connectPatiently(made: LosslessCastClient, host: String, code: String) {
        var attempt = 1
        while (true) {
            try {
                made.connect(host, code)
                return
            } catch (problem: LosslessCastException) {
                // The app on the TV may also just be opening.
                if (problem.reason != LosslessCastException.Reason.Unreachable || attempt++ >= 8) throw problem
                delay(1_500L)
            }
        }
    }

    fun disconnect(stopPlayback: Boolean, resumeHere: Boolean = stopPlayback) {
        val old = client ?: return
        turn++
        client = null
        restUntil = TimeSource.Monotonic.markNow() + REST_AFTER_DISCONNECT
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
        tracks = null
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
        if (subtitleKey.isNotEmpty() || request.subtitleOnline) request.subtitleMimeType?.let { fields += "submime" to it }
        if (request.subtitleOnline) request.subtitleUrl?.let { fields += "suburl" to it }
        if (direct) {
            fields += "url" to request.url
            fields += "headers" to LosslessCastWire.text(request.headers.toList())
        }
        fields += request.extras()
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

    // ---- a newer TV app
    private fun offerUpdateOnce() {
        val connected = client ?: return
        if (connected.version >= APP_VERSION || updateOffered) return
        updateOffered = true
        scope.launch {
            present(
                title = getString(Res.string.player_cast_tv_update),
                message = getString(Res.string.player_cast_tv_update_hint),
                buttons = listOf(getString(Res.string.player_cast_tv_update) to { updateTvApp() }),
            )
        }
    }

    /** The TV fetches the file from here, and Android asks there before it installs anything. */
    private fun updateTvApp() {
        scope.launch {
            val app = try {
                Res.readBytes(APP_FILE)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                InAppLogger.warn(TAG, "the TV app is missing from this build")
                return@launch
            }
            val key = "/" + NSUUID().UUIDString + ".apk"
            appUpdate = key to app
            command("cmd" to "update", "key" to key, "sha256" to withContext(Dispatchers.IO) { sha256(app) })
            say(Res.string.player_cast_tv_update_sent)
        }
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = UByteArray(CC_SHA256_DIGEST_LENGTH)
        bytes.usePinned { input ->
            digest.usePinned { CC_SHA256(input.addressOf(0), bytes.size.convert(), it.addressOf(0)) }
        }
        return digest.joinToString("") { it.toString(16).padStart(2, '0') }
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

    private suspend fun ask(title: String, keyboard: Long, text: String = "", onAnswer: (String) -> Unit) {
        val alert = UIAlertController.alertControllerWithTitle(title, null, UIAlertControllerStyleAlert)
        alert.addTextFieldWithConfigurationHandler { field ->
            field?.keyboardType = keyboard
            field?.text = text
        }
        alert.addAction(UIAlertAction.actionWithTitle(getString(Res.string.action_cancel), UIAlertActionStyleCancel) { giveUp() })
        alert.addAction(
            UIAlertAction.actionWithTitle(getString(Res.string.action_ok), UIAlertActionStyleDefault) {
                val answer = (alert.textFields?.firstOrNull() as? UITextField)?.text?.trim().orEmpty()
                if (answer.isNotEmpty()) onAnswer(answer) else giveUp()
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

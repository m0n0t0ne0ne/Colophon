package io.github.m0n0t0ne0ne.colophon.playback

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import io.github.m0n0t0ne0ne.colophon.MainActivity
import io.github.m0n0t0ne0ne.colophon.R
import io.github.m0n0t0ne0ne.colophon.core.JumpHistory
import io.github.m0n0t0ne0ne.colophon.core.Resume
import io.github.m0n0t0ne0ne.colophon.core.SectionMap
import io.github.m0n0t0ne0ne.colophon.core.Timeline
import io.github.m0n0t0ne0ne.colophon.data.ChapterSet
import io.github.m0n0t0ne0ne.colophon.data.ColophonDatabase
import io.github.m0n0t0ne0ne.colophon.data.PositionHistory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import kotlin.math.abs

private const val SAVE_INTERVAL_MS = 5_000L
// A tick of normal playback moves the position at most this far; a bigger jump is a skip.
private const val PLAYBACK_STEP_MAX_MS = 10_000L
private const val JUMP_WORTH_REMEMBERING_MS = 60_000L
private const val FINISHED_MARGIN_MS = 30_000L

private const val JUMP_MS = 30_000L
private const val ACTION_JUMP_BACK = "io.github.m0n0t0ne0ne.colophon.JUMP_BACK"
private const val ACTION_JUMP_FORWARD = "io.github.m0n0t0ne0ne.colophon.JUMP_FORWARD"

/** The real player, for the app's screens: the session's player reports positions within a chapter. */
private object RawPlayer {
    var current: Player? = null
}

private fun mediaId(bookId: Long, index: Int) = "$bookId:$index"
internal fun parseId(id: String?): Pair<Long, Int>? {
    val parts = id?.split(':') ?: return null
    return (parts.getOrNull(0)?.toLongOrNull() ?: return null) to (parts.getOrNull(1)?.toIntOrNull() ?: return null)
}

/** Saves the position from here, so it keeps working when the app's screens are gone. */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val durations = HashMap<Long, List<Long>>()
    private var saver: Job? = null
    @Volatile private var pausedAt = 0L
    @Volatile private var currentBook: Long? = null
    private var sections: Job? = null
    private var raw: Player? = null
    private var sectionsBook: Long? = null

    private val sessionCallback = object : MediaSession.Callback {
        @OptIn(UnstableApi::class)
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult =
            MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(
                    MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                        .add(SessionCommand(ACTION_JUMP_BACK, Bundle.EMPTY))
                        .add(SessionCommand(ACTION_JUMP_FORWARD, Bundle.EMPTY))
                        .build(),
                )
                .build()

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            val player = session.player as? ChapterPlayer
            when (customCommand.customAction) {
                ACTION_JUMP_BACK -> player?.jump(-JUMP_MS)
                ACTION_JUMP_FORWARD -> player?.jump(JUMP_MS)
                else -> return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED))
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        // When the system reclaims the paused service and later offers a "resume" entry (lock screen,
        // media widget), it asks what to play. Returning the last book rebinds the controls to Colophon
        // with its title and cover, so the entry opens the app instead of falling back to the audio file.
        @OptIn(UnstableApi::class)
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaItemsWithStartPosition> {
            val future = SettableFuture.create<MediaItemsWithStartPosition>()
            scope.launch {
                runCatching {
                    val dao = ColophonDatabase.get(this@PlaybackService).dao()
                    val book = dao.lastPlayedBook() ?: error("no recent book")
                    val bookFiles = dao.files(book.id).takeIf { it.isNotEmpty() } ?: error("no files")
                    val artwork = book.coverPath?.let { Uri.fromFile(File(it)) }
                    val items = bookFiles.map { f ->
                        MediaItem.Builder()
                            .setMediaId(mediaId(book.id, f.idx))
                            .setUri(f.uri)
                            .setMediaMetadata(
                                MediaMetadata.Builder().setTitle(book.title).setArtist(book.author).setArtworkUri(artwork).build(),
                            )
                            .build()
                    }
                    val durations = bookFiles.map { it.durationMs }
                    // Resume at the saved spot (for a finished book that's the end), never restart from
                    // chapter one — the system resuming must not silently replay a completed book.
                    val start = book.positionMs.coerceAtLeast(0)
                    val (index, offset) = Timeline.locate(durations, start)
                    MediaItemsWithStartPosition(items, index, offset)
                }.fold({ future.set(it) }, { future.setException(it) })
            }
            return future
        }
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        // Media3's default small icon is a generic play button, and launchers and
        // media widgets show this icon to identify the app that is playing.
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).build().apply {
                setSmallIcon(R.drawable.ic_notification)
            },
        )
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(JUMP_MS)
            .setSeekForwardIncrementMs(JUMP_MS)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        raw = player
        RawPlayer.current = player
        player.repeatMode = Player.REPEAT_MODE_OFF
        val chapterPlayer = ChapterPlayer(player)
        player.addListener(object : Player.Listener {
            // A finished book stops at the end instead of looping back to chapter one. Pausing here
            // also records the finished position so the cue and series progress stay correct.
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) {
                    player.playWhenReady = false
                    scope.launch { save(player) }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                scope.launch { save(player) }
                saver?.cancel()
                if (isPlaying) saver = scope.launch {
                    while (isActive) {
                        delay(SAVE_INTERVAL_MS)
                        save(player)
                    }
                }
            }

            // Uses the play/pause intent, which (unlike isPlaying) doesn't flip during buffering
            // or seeking, so the resume rewind fires once and can't re-trigger itself.
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady) {
                    pausedAt = System.currentTimeMillis()
                } else if (pausedAt > 0L) {
                    val awayMs = System.currentTimeMillis() - pausedAt
                    pausedAt = 0L
                    scope.launch { rewindForResume(player, awayMs) }
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val book = parseId(mediaItem?.mediaId)?.first
                // A different book shouldn't inherit a pause from the last one.
                if (book != currentBook) { currentBook = book; pausedAt = 0L }
                watchSections(chapterPlayer, book)
            }

            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                if (reason != Player.DISCONTINUITY_REASON_SEEK) return
                val before = parseId(old.mediaItem?.mediaId) ?: return
                val after = parseId(new.mediaItem?.mediaId) ?: return
                if (before.first != after.first) return
                scope.launch {
                    val files = durationsFor(before.first)
                    if (files.isEmpty()) return@launch
                    val from = Timeline.global(files, before.second, old.positionMs)
                    val to = Timeline.global(files, after.second, new.positionMs)
                    val dao = ColophonDatabase.get(this@PlaybackService).dao()
                    val last = dao.lastHistory(before.first)?.positionMs
                    if (JumpHistory.shouldRemember(from, to, files.sum(), last)) {
                        dao.insertHistory(PositionHistory(bookId = before.first, positionMs = from, at = System.currentTimeMillis()))
                        dao.trimHistory(before.first)
                    }
                    save(player)
                }
            }
        })
        session = MediaSession.Builder(this, chapterPlayer)
            .setCallback(sessionCallback)
            .setSessionActivity(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_OPEN_PLAYER),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .setCustomLayout(
                listOf(
                    jumpButton(CommandButton.ICON_SKIP_BACK_30, "Back 30 seconds", ACTION_JUMP_BACK),
                    jumpButton(CommandButton.ICON_SKIP_FORWARD_30, "Forward 30 seconds", ACTION_JUMP_FORWARD),
                ),
            )
            .build()
    }

    @OptIn(UnstableApi::class)
    private fun jumpButton(icon: Int, name: String, action: String): CommandButton =
        CommandButton.Builder(icon)
            .setDisplayName(name)
            .setSessionCommand(SessionCommand(action, Bundle.EMPTY))
            .build()

    /** Keeps the controls in step with the book's chapters, including edits made while it plays. */
    private fun watchSections(player: ChapterPlayer, bookId: Long?) {
        if (bookId == sectionsBook) return
        sectionsBook = bookId
        sections?.cancel()
        player.setBook(null)
        if (bookId == null) return
        sections = scope.launch {
            val dao = ColophonDatabase.get(this@PlaybackService).dao()
            val files = dao.files(bookId).map { it.durationMs }
            val book = dao.book(bookId)
            dao.chaptersFlow(bookId, ChapterSet.CURRENT).collect { chapters ->
                val total = files.sum()
                player.setBook(
                    if (chapters.isNotEmpty()) {
                        BookSections(bookId, files, SectionMap(chapters.map { it.startMs }, total), chapters.map { it.title })
                    } else {
                        // Without chapters, each file is a section; a single file is just the book.
                        val starts = files.runningFold(0L) { sum, d -> sum + d }.dropLast(1)
                        val titles = if (files.size > 1) files.indices.map { "Part ${it + 1}" } else listOf(book?.title)
                        BookSections(bookId, files, SectionMap(starts, total), titles)
                    },
                )
            }
        }
    }

    /** On resuming after a pause, skip back by the amount the away time calls for. */
    private suspend fun rewindForResume(player: Player, awayMs: Long) {
        val (bookId, index) = parseId(player.currentMediaItem?.mediaId) ?: return
        val sec = getSharedPreferences("settings", Context.MODE_PRIVATE).getInt("resumeRewindSec", 15)
        val rewind = Resume.rewindMs(awayMs, sec)
        if (rewind <= 0L) return
        val files = durationsFor(bookId)
        if (files.isEmpty()) return
        val target = (Timeline.global(files, index, player.currentPosition) - rewind).coerceAtLeast(0)
        val (i, offset) = Timeline.locate(files, target)
        player.seekTo(i, offset)
    }

    private suspend fun durationsFor(bookId: Long): List<Long> =
        durations[bookId] ?: ColophonDatabase.get(this).dao().files(bookId).map { it.durationMs }.also { durations[bookId] = it }

    private suspend fun save(player: Player) {
        val (bookId, index) = parseId(player.currentMediaItem?.mediaId) ?: return
        val position = player.currentPosition
        val files = durationsFor(bookId)
        if (files.isEmpty()) return
        val global = Timeline.global(files, index, position)
        val finished = files.sum() - global < FINISHED_MARGIN_MS
        val dao = ColophonDatabase.get(this).dao()
        dao.savePosition(bookId, global, System.currentTimeMillis(), finished)
        // Playing a book again brings it back to Continue listening.
        if (player.isPlaying) dao.setHidden(bookId, false)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = session?.player
        // Keep the session alive while a book is loaded, even when paused, so the book stays in the
        // media controls and you can resume from the lock screen. Only stop when nothing is loaded.
        if (player == null || player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        session?.let { s ->
            raw?.let { player -> runBlocking { save(player) } }
            s.release()
            s.player.release()
        }
        RawPlayer.current = null
        raw = null
        session = null
        scope.cancel()
        super.onDestroy()
    }
}

data class PlayerState(
    val bookId: Long? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val playing: Boolean = false,
    val speed: Float = 1f,
    val sleepLeftMs: Long? = null,
    val sleepChoice: String? = null,
    val error: String? = null,
)

/** The screens' single handle on playback. */
class PlayerHub(private val context: Context) {
    private val dao = ColophonDatabase.get(context).dao()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var controller: MediaController? = null
    private var files: List<Long> = emptyList()
    private var sleepJob: Job? = null
    @Volatile private var sleepRemainingMs = 0L
    @Volatile private var sleepEndOfChapter = false
    @Volatile private var sleepTargetMs = 0L
    @Volatile private var sleepLastPos = -1L
    @Volatile private var sleepChapterStarts: List<Long> = emptyList()
    private var shake: ShakeDetector? = null
    private var shakeTester: ShakeDetector? = null
    private val _shakeTest = MutableStateFlow<ShakeTest?>(null)
    /** The running shake test, or null when none is running. */
    val shakeTest: StateFlow<ShakeTest?> = _shakeTest.asStateFlow()
    /** How hard a shake must be to count; set from the sleep timer sheet. */
    @Volatile var shakeStrength = ShakeStrength.Medium
        set(value) {
            field = value
            _shakeTest.value = _shakeTest.value?.copy(counted = null)
        }
    /** The notification sound and its volume, set from settings. */
    @Volatile var chimeSound = Chime.Deep
    @Volatile var chimeVolume = 85
    /** Seconds to skip back when resuming after a long pause; set from settings. */
    @Volatile var longAwayRewindSec = 15
    private val _state = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = _state.asStateFlow()

    init {
        scope.launch {
            while (isActive) {
                refresh()
                delay(500)
            }
        }
    }

    private suspend fun connected(): MediaController {
        controller?.let { if (it.isConnected) return it }
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        val c = suspendCancellableCoroutine<MediaController> { cont ->
            future.addListener(
                { runCatching { future.get() }.onSuccess { cont.resumeWith(Result.success(it)) }.onFailure { cont.cancel(it) } },
                ContextCompat.getMainExecutor(context),
            )
        }
        c.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                _state.value = _state.value.copy(error = "This file couldn't be played. It may have been moved or damaged.", playing = false)
            }
        })
        controller = c
        return c
    }

    private fun refresh() {
        val connected = controller ?: return
        val c: Player = RawPlayer.current ?: connected
        val parsed = parseId(c.currentMediaItem?.mediaId) ?: return
        if (parsed.first != _state.value.bookId && files.isEmpty()) {
            scope.launch { files = dao.files(parsed.first).map { it.durationMs } }
            return
        }
        if (files.isEmpty()) return
        _state.value = _state.value.copy(
            bookId = parsed.first,
            positionMs = Timeline.global(files, parsed.second, c.currentPosition),
            durationMs = files.sum(),
            playing = c.isPlaying,
            speed = c.playbackParameters.speed,
        )
    }

    suspend fun open(bookId: Long, autoplay: Boolean, startAtMs: Long? = null) {
        val c = connected()
        val current = parseId(c.currentMediaItem?.mediaId)?.first
        if (current == bookId) {
            if (startAtMs != null) seekTo(startAtMs)
            if (autoplay) c.play()
            return
        }
        val book = dao.book(bookId) ?: return
        val bookFiles = dao.files(bookId)
        if (bookFiles.isEmpty()) return
        files = bookFiles.map { it.durationMs }
        val artwork = book.coverPath?.let { Uri.fromFile(File(it)) }
        val items = bookFiles.map { f ->
            MediaItem.Builder()
                .setMediaId(mediaId(bookId, f.idx))
                .setUri(f.uri)
                .setMediaMetadata(
                    MediaMetadata.Builder().setTitle(book.title).setArtist(book.author).setArtworkUri(artwork).build(),
                )
                .build()
        }
        val away = if (book.lastPlayedAt > 0) System.currentTimeMillis() - book.lastPlayedAt else 0
        val start = startAtMs ?: if (book.finished) 0 else (book.positionMs - Resume.rewindMs(away, longAwayRewindSec)).coerceAtLeast(0)
        val (index, offset) = Timeline.locate(files, start)
        c.setMediaItems(items, index, offset)
        c.setPlaybackSpeed(book.speed)
        c.prepare()
        c.playWhenReady = autoplay
        _state.value = PlayerState(bookId = bookId, positionMs = start, durationMs = files.sum(), playing = autoplay, speed = book.speed)
    }

    fun togglePlay() { controller?.let { if (it.isPlaying) it.pause() else it.play() } }
    fun pause() { controller?.pause() }

    fun seekTo(globalMs: Long) {
        val c = controller ?: return
        if (files.isEmpty()) return
        val (index, offset) = Timeline.locate(files, globalMs.coerceAtLeast(0))
        c.seekTo(index, offset)
        _state.value = _state.value.copy(positionMs = globalMs)
    }

    fun seekBy(deltaMs: Long) = seekTo(_state.value.positionMs + deltaMs)

    fun setSpeed(speed: Float) {
        controller?.setPlaybackSpeed(speed)
        _state.value.bookId?.let { id -> scope.launch { dao.saveSpeed(id, speed) } }
    }

    /**
     * Starts (or clears) a sleep timer.
     * A duration timer only runs down while the book is playing. An end-of-chapter timer follows
     * the current chapter, so skipping re-targets it and pausing the book holds it.
     */
    fun setSleep(durationMs: Long?, chime: Boolean = false, shakeExtendMs: Long = 0L, endOfChapter: Boolean = false, choice: String? = null) {
        sleepJob?.cancel()
        stopShake()
        if (!endOfChapter && (durationMs == null || durationMs <= 0)) {
            sleepRemainingMs = 0
            sleepEndOfChapter = false
            _state.value = _state.value.copy(sleepLeftMs = null, sleepChoice = null)
            return
        }
        sleepEndOfChapter = endOfChapter
        sleepRemainingMs = durationMs ?: 0
        _state.value = _state.value.copy(sleepChoice = choice)
        if (shakeExtendMs > 0) startShake(shakeExtendMs)
        var chimed = false
        sleepJob = scope.launch {
            if (sleepEndOfChapter) {
                sleepChapterStarts = _state.value.bookId?.let { dao.chapters(it, ChapterSet.CURRENT).map { c -> c.startMs } } ?: emptyList()
                sleepTargetMs = chapterEndAfter(_state.value.positionMs)
                sleepLastPos = -1L
            }
            while (true) {
                val playing = (RawPlayer.current ?: controller)?.isPlaying == true
                val remaining: Long
                if (sleepEndOfChapter) {
                    val pos = _state.value.positionMs
                    val step = pos - sleepLastPos
                    when {
                        // Normal playback reached the chapter's end: stop here.
                        sleepLastPos in 0 until pos && step <= PLAYBACK_STEP_MAX_MS && pos >= sleepTargetMs -> {
                            controller?.pause(); break
                        }
                        // A skip (forward, back, or to another chapter) re-targets to the chapter now playing.
                        sleepLastPos >= 0 && (step < 0 || step > PLAYBACK_STEP_MAX_MS) -> {
                            sleepTargetMs = chapterEndAfter(pos)
                        }
                    }
                    sleepLastPos = pos
                    remaining = (sleepTargetMs - pos).coerceAtLeast(0)
                } else {
                    remaining = sleepRemainingMs
                }
                _state.value = _state.value.copy(sleepLeftMs = remaining)
                if (chime && !chimed && remaining in 1..60_000) { chimed = true; playChime() }
                if (remaining > 60_000) chimed = false
                if (!sleepEndOfChapter && remaining <= 0) break
                delay(1000)
                if (!sleepEndOfChapter && playing) sleepRemainingMs -= 1000
            }
            controller?.pause()
            stopShake()
            sleepEndOfChapter = false
            _state.value = _state.value.copy(sleepLeftMs = null, sleepChoice = null)
        }
    }

    /** The global time at which the chapter containing [pos] ends: the next chapter start, or the book's end. */
    private fun chapterEndAfter(pos: Long): Long =
        sleepChapterStarts.firstOrNull { it > pos } ?: _state.value.durationMs.coerceAtLeast(pos + 1)

    private fun startShake(extendMs: Long) {
        val manager = context.getSystemService(SensorManager::class.java) ?: return
        val sensor = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        val detector = ShakeDetector({ shakeStrength }) {
            scope.launch {
                when {
                    // A shake made while testing never adds time.
                    _shakeTest.value != null -> Unit
                    sleepEndOfChapter -> {
                        // Turn the end-of-chapter timer into a fixed one so it can run past the chapter.
                        sleepRemainingMs = (sleepTargetMs - _state.value.positionMs).coerceAtLeast(0) + extendMs
                        sleepEndOfChapter = false
                        playShakeAck()
                    }
                    sleepRemainingMs > 0 -> { sleepRemainingMs += extendMs; playShakeAck() }
                }
            }
        }
        shake = detector
        manager.registerListener(detector, sensor, SensorManager.SENSOR_DELAY_UI)
    }

    /** Listens for shakes and plays the notification sound for each that counts, leaving the timer alone. */
    fun startShakeTest() {
        if (shakeTester != null) return
        val manager = context.getSystemService(SensorManager::class.java) ?: return
        val sensor = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        _shakeTest.value = ShakeTest()
        val detector = ShakeDetector(
            { shakeStrength },
            onReading = { force, settling -> _shakeTest.value = _shakeTest.value?.next(force, settling) },
        ) {
            _shakeTest.value = _shakeTest.value?.copy(counted = true)
            playShakeAck()
        }
        shakeTester = detector
        manager.registerListener(detector, sensor, SensorManager.SENSOR_DELAY_UI)
    }

    fun stopShakeTest() {
        shakeTester?.let { context.getSystemService(SensorManager::class.java)?.unregisterListener(it) }
        shakeTester = null
        _shakeTest.value = null
    }

    /** Plays the chosen notification sound at the chosen volume. */
    fun preview() = playTone()

    private fun playShakeAck() = playTone()

    private fun playTone() = ChimeSynth.play(chimeSound, chimeVolume)

    private fun stopShake() {
        shake?.let { context.getSystemService(SensorManager::class.java)?.unregisterListener(it) }
        shake = null
    }

    private fun playChime() = playTone()

    fun clearError() { _state.value = _state.value.copy(error = null) }

    fun forget(bookId: Long) {
        val c = controller ?: return
        if (parseId(c.currentMediaItem?.mediaId)?.first == bookId) {
            c.stop()
            c.clearMediaItems()
            files = emptyList()
            _state.value = PlayerState()
        }
    }
}

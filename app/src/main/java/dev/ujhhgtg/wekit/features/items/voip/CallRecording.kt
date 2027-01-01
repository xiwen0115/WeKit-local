package dev.ujhhgtg.wekit.features.items.voip

import android.app.Activity
import android.content.ContentValues
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ujhhgtg.reflekt.firstMethod
import dev.ujhhgtg.wekit.R
import dev.ujhhgtg.wekit.features.core.ClickableFeature
import dev.ujhhgtg.wekit.features.core.FeatureCategoryIds
import dev.ujhhgtg.wekit.features.api.core.WeDatabaseApi
import dev.ujhhgtg.wekit.preferences.WePrefs.Companion.prefOption
import dev.ujhhgtg.wekit.ui.content.AlertDialogContent
import dev.ujhhgtg.wekit.ui.content.TextButton
import dev.ujhhgtg.wekit.ui.content.m3.BaseWidget
import dev.ujhhgtg.wekit.ui.content.m3.DropDownMenuWidget
import dev.ujhhgtg.wekit.ui.content.m3.DropdownOption
import dev.ujhhgtg.wekit.ui.content.m3.SegmentedColumn
import dev.ujhhgtg.wekit.ui.content.m3.TextFieldDialogWidget
import dev.ujhhgtg.wekit.ui.utils.showComposeDialog
import dev.ujhhgtg.wekit.utils.HostInfo
import dev.ujhhgtg.wekit.utils.VoipRecorder
import dev.ujhhgtg.wekit.utils.WeLogger
import dev.ujhhgtg.wekit.utils.android.showToast
import dev.ujhhgtg.wekit.utils.fs.KnownPaths
import dev.ujhhgtg.wekit.utils.fs.asPath
import dev.ujhhgtg.wekit.utils.fs.createDirsSafe
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * Records both directions of a WeChat voice/video call into one audio file.
 *
 * Call audio is captured by hooking the framework classes WeChat itself uses:
 * `AudioRecord` carries the microphone (uplink) and `AudioTrack` the decoded
 * speaker stream (downlink). Every chunk is timestamped, and when the call ends
 * the two tracks are aligned and mixed by the native mixer
 * (`wekit-native/src/voip_recorder.rs`) into a single mono file written under
 * [storageDirectory].
 */
object CallRecording : ClickableFeature() {

    override val technicalId = "通话实时录音"
    override val nameRes = R.string.feature_call_recording_name
    override val descriptionRes = R.string.feature_call_recording_description
    override val categoryIds = listOf(FeatureCategoryIds.VOIP)

    private const val TAG = "CallRecording"
    private const val DEFAULT_DIRECTORY = "微信录音"
    private const val LEGACY_DEFAULT_DIRECTORY = "voip_recordings"
    /**
     * Message types WeChat writes for a finished call entry in `message`.
     * The entry names the conversation the call happened in.
     */
    private val CALL_MESSAGE_TYPES = setOf(50, 42, 64)
    /** How often the call entry is looked for after the call screen closes. */
    private const val PEER_LOOKUP_ATTEMPTS = 8
    private const val PEER_LOOKUP_INTERVAL_MS = 400L
    /** Only a call entry this recent is taken as the call that just ended. */
    private const val PEER_LOOKUP_WINDOW_SECONDS = 600L
    /** Direction codes shared with the native recorder. */
    private const val KIND_UP = 0
    private const val KIND_DOWN = 1
    private const val FORMAT_MP3 = "mp3"
    private const val FORMAT_WAV = "wav"

    /** How often the staging folder is swept for finished recordings. */
    private const val PUBLISH_INTERVAL_MS = 5_000L
    /** A file is considered finished once nothing touched it for this long. */
    private const val PUBLISH_SETTLE_MS = 10_000L
    /** How long the finished-recording notice keeps waiting for the mixer. */
    private const val REPORT_TIMEOUT_SECONDS = 120

    /** Bytes captured per direction, logged as the call progresses. */
    private val upSamples = java.util.concurrent.atomic.AtomicLong()
    private val downSamples = java.util.concurrent.atomic.AtomicLong()

    /** True between the call Activity's onCreate and onDestroy. */
    @Volatile
    private var callActive = false
    /** True once the peer display name has been found and handed to the mixer. */
    @Volatile
    private var peerResolved = false
    private var tapsInstalled = false

    /** Result of the shared-storage probe, cached per directory name. */
    @Volatile
    private var writableProbe: Pair<String, Boolean>? = null
    private var publisher: Thread? = null

    /**
     * Staging files already handed to MediaStore. Kept because removing the source can fail
     * while the native recorder still holds it open, and a sweep must never publish twice.
     */
    private val publishedKeys = HashSet<String>()

    private var directoryName by prefOption("call_recording_directory", DEFAULT_DIRECTORY)
    private var outputFormat by prefOption("call_recording_format", FORMAT_MP3)

    /**
     * Class-name fragments that identify a call screen. WeChat has renamed the
     * concrete Activities between builds and uses different ones for audio,
     * video and group calls, so the screen is matched by package instead of by
     * class name.
     */
    private val CALL_SCREEN_MARKERS = listOf("plugin.voip", "plugin.multitalk")
    /** Delays after `onResume` at which the peer name is read off the call screen. */
    private val PEER_RESOLVE_DELAYS_MS = listOf(800L, 2_000L, 4_000L, 9_000L)

    override fun onEnable() {
        // Older builds stored recordings under the module's private data folder;
        // move anyone still on that default over to the new shared location.
        if (directoryName == LEGACY_DEFAULT_DIRECTORY) directoryName = DEFAULT_DIRECTORY
        installTaps()
        installJavaAudioTaps()
        if (!sharedDirectoryWritable()) startPublisher()
        installActivityHooks()
    }

    /**
     * Hooks the framework `Activity` lifecycle and picks call screens out of it.
     *
     * Hooking the base class instead of individual WeChat Activities keeps the
     * recorder working on every supported host build (8.0.65 - 8.0.81+): no
     * class name has to survive an update, only the `plugin.voip` /
     * `plugin.multitalk` package those screens live in.
     */
    private fun installActivityHooks() {
        runCatching {
            Activity::class.java.firstMethod { name("onCreate"); parameterCount(1) }.hookBefore {
                val activity = thisObject as Activity
                if (!isCallScreen(activity)) return@hookBefore
                beginCall(activity)
            }
            WeLogger.i(TAG, "hooked Activity#onCreate")
        }.onFailure { WeLogger.w(TAG, "unable to hook Activity#onCreate", it) }

        runCatching {
            Activity::class.java.firstMethod { name("onResume"); parameterCount(0) }.hookAfter {
                val activity = thisObject as Activity
                if (!isCallScreen(activity)) return@hookAfter
                WeLogger.i(TAG, "call onResume: ${activity.javaClass.name}")
                RecordingHint.show(activity)
            }
            WeLogger.i(TAG, "hooked Activity#onResume")
        }.onFailure { WeLogger.w(TAG, "unable to hook Activity#onResume", it) }

        runCatching {
            Activity::class.java.firstMethod { name("onDestroy"); parameterCount(0) }.hookAfter {
                val activity = thisObject as Activity
                if (!isCallScreen(activity) || !callActive) return@hookAfter
                WeLogger.i(TAG, "call onDestroy: ${activity.javaClass.name}")
                endCall(activity)
            }
            WeLogger.i(TAG, "hooked Activity#onDestroy")
        }.onFailure { WeLogger.w(TAG, "unable to hook Activity#onDestroy", it) }
    }

    private fun isCallScreen(activity: Activity): Boolean {
        val className = activity.javaClass.name
        return CALL_SCREEN_MARKERS.any { className.contains(it) }
    }

    private fun beginCall(activity: Activity) {
        WeLogger.i(TAG, "call onCreate: ${activity.javaClass.name}")
        // A new call must never report the previous call's file.
        VoipRecorder.clearLastSaved()
        installTaps()
        peerResolved = false
        callActive = true
        RecordingHint.show(activity)
        WeLogger.i(TAG, "call onCreate finished: ${activity.javaClass.name}")
    }

    private fun endCall(activity: Activity) {
        callActive = false
        RecordingHint.hide(activity)
        // WeChat writes the call entry into its own message table a moment
        // after the call screen closes, and that entry names the peer, so both
        // the lookup and the finalize move off the UI thread.
        thread(isDaemon = true, name = "voip-finish") {
            runCatching { resolvePeerFromRecentMessages() }
                .onFailure { WeLogger.w(TAG, "peer lookup failed", it) }
            runCatching { VoipRecorder.flush() }
                .onFailure { WeLogger.w(TAG, "failed to finalize the recording", it) }
            awaitSavedRecording()
        }
    }

    /**
     * Waits for the native mixer to finish, moves the file to its final home and
     * announces the location while the user is still looking at the call screen.
     */
    private fun awaitSavedRecording() {
        thread(isDaemon = true, name = "voip-report") {
            repeat(REPORT_TIMEOUT_SECONDS) {
                val location = deliverFinishedRecording()
                if (location != null) {
                    WeLogger.i(TAG, "announced saved recording: $location")
                    val message = localizedVoipString(R.string.voip_recording_saved_to, location)
                    Handler(Looper.getMainLooper()).post { showToast(message) }
                    return@thread
                }
                Thread.sleep(1_000)
            }
            WeLogger.w(TAG, "no recording was produced for the call that just ended")
        }
    }

    /**
     * Hands the finished recording to its final location and returns the path a
     * user can open. Returns null while the native recorder is still mixing.
     */
    private fun deliverFinishedRecording(): String? {
        val path = VoipRecorder.lastSavedFile()
        if (path.isEmpty()) return null
        val file = path.asPath
        if (!file.exists()) return null
        if (sharedDirectoryWritable()) return file.toString()
        if (!publish(file)) return null
        file.deleteIfExists()
        return "/storage/emulated/0/${publishedRelativePath()}/${file.name}"
    }

    override fun onDisable() {
        runCatching { VoipRecorder.uninstall() }
            .onFailure { WeLogger.w(TAG, "failed to remove the native taps", it) }
    }

    private fun installTaps(): Boolean {
        if (VoipRecorder.isInstalled()) return true
        val directory = storageDirectory()
        val installed = runCatching {
            VoipRecorder.install(directory.toString(), outputFormat)
        }.getOrElse {
            WeLogger.e(TAG, "native tap installation threw", it)
            false
        }
        if (installed) {
            WeLogger.i(TAG, "recording taps installed, output: $directory, format=$outputFormat")
        } else {
            WeLogger.w(TAG, "the native recorder refused to arm")
        }
        return installed
    }

    /**
     * Hooks the framework audio classes and feeds every captured block to the
     * native mixer.
     *
     * WeChat performs all call audio through `AudioRecord` (microphone) and
     * `AudioTrack` (speaker), so tapping those two classes covers every
     * supported host build: no native symbol, no version-specific offset. The
     * captured blocks carry the stream's own sample rate, which the mixer infers
     * from the block timestamps.
     */
    private fun installJavaAudioTaps() {
        if (tapsInstalled) return
        tapsInstalled = true

        runCatching {
            android.media.AudioRecord::class.java.declaredMethods
                .filter { it.name == "read" && it.parameterCount == 3 }
                .forEach { method ->
                    method.hookAfter {
                        val read = result as? Int ?: return@hookAfter
                        if (read <= 0) return@hookAfter
                        when (val source = args[0]) {
                            is ShortArray -> pushSamples(KIND_UP, source, args[1] as Int, read)
                            is ByteArray -> pushBytes(KIND_UP, source, args[1] as Int, read)
                            is ByteBuffer -> pushRemainder(KIND_UP, source, read)
                        }
                    }
                }
        }.onFailure { WeLogger.w(TAG, "cannot hook AudioRecord.read", it) }

        runCatching {
            android.media.AudioTrack::class.java.declaredMethods
                .filter { it.name == "write" && it.parameterCount == 3 }
                .forEach { method ->
                    // Captured before the call so the buffer still holds the data.
                    method.hookBefore {
                        when (val source = args[0]) {
                            is ShortArray -> pushSamples(KIND_DOWN, source, args[1] as Int, args[2] as Int)
                            is ByteArray -> pushBytes(KIND_DOWN, source, args[1] as Int, args[2] as Int)
                            is ByteBuffer -> pushWindow(KIND_DOWN, source, source.position(), args[1] as Int)
                        }
                    }
                }
        }.onFailure { WeLogger.w(TAG, "cannot hook AudioTrack.write", it) }

        WeLogger.i(TAG, "call audio taps installed on AudioRecord/AudioTrack")
        thread(isDaemon = true, name = "voip-audio-tap") {
            while (true) {
                Thread.sleep(5_000)
                if (!callActive) continue
                WeLogger.i(
                    TAG,
                    "call audio: mic=${upSamples.get()} B, speaker=${downSamples.get()} B",
                )
            }
        }
    }

    private fun pushSamples(kind: Int, source: ShortArray, offset: Int, count: Int) {
        if (offset < 0 || offset > source.size) return
        val limit = minOf(count, source.size - offset)
        if (limit <= 0) return
        pushBlock(kind, source.copyOfRange(offset, offset + limit))
    }

    private fun pushBytes(kind: Int, source: ByteArray, offset: Int, count: Int) {
        if (offset < 0 || offset > source.size) return
        val limit = minOf(count, source.size - offset) and 1.inv()
        if (limit <= 1) return
        pushBlock(kind, bytesToShorts(source, offset, limit))
    }

    /** Downlink block that is still pending in the buffer, i.e. before a write. */
    private fun pushWindow(kind: Int, buffer: ByteBuffer, offset: Int, count: Int) {
        val duplicate = buffer.duplicate()
        val length = minOf(count, duplicate.limit() - offset) and 1.inv()
        if (length <= 1) return
        val copy = ByteArray(length)
        duplicate.position(offset)
        duplicate.get(copy, 0, length)
        pushBlock(kind, bytesToShorts(copy, 0, length))
    }

    /** Uplink block that `read` has just filled, ending at the current position. */
    private fun pushRemainder(kind: Int, buffer: ByteBuffer, read: Int) {
        val end = buffer.position()
        val start = (end - read).coerceAtLeast(0)
        pushWindow(kind, buffer, start, end - start)
    }

    private fun bytesToShorts(source: ByteArray, offset: Int, length: Int): ShortArray {
        val samples = ShortArray(length / 2)
        for (index in samples.indices) {
            val low = source[offset + index * 2].toInt() and 0xFF
            val high = source[offset + index * 2 + 1].toInt()
            samples[index] = ((high shl 8) or low).toShort()
        }
        return samples
    }

    private fun pushBlock(kind: Int, samples: ShortArray) {
        if (!callActive || samples.isEmpty()) return
        upSamples.addAndGet(if (kind == KIND_UP) samples.size * 2L else 0L)
        downSamples.addAndGet(if (kind == KIND_DOWN) samples.size * 2L else 0L)
        runCatching { VoipRecorder.pushPcm(kind, samples) }
            .onFailure { WeLogger.w(TAG, "cannot hand a captured block to the recorder", it) }
    }

    /** Applies a changed directory/format to an already installed tap set. */
    private fun applySettings() {
        if (!VoipRecorder.isInstalled()) return
        runCatching { VoipRecorder.install(storageDirectory().toString(), outputFormat) }
            .onFailure { WeLogger.w(TAG, "failed to apply recording settings", it) }
    }

    /**
     * Names the recording after the peer WeChat itself recorded for the call.
     *
     * Neither the call Intent nor the call screen carries the peer: the call UI
     * is drawn by the native renderer, so no text can be read out of it. What
     * WeChat does write is a call entry in its own message table, holding the
     * conversation the call happened in. That entry lands just after the call
     * ends, so the lookup is retried for a few seconds before finalizing.
     */
    private fun resolvePeerFromRecentMessages(): Boolean {
        repeat(PEER_LOOKUP_ATTEMPTS) {
            val talker = recentCallTalker()
            if (talker != null) {
                val name = runCatching { WeDatabaseApi.getDisplayName(talker) }
                    .getOrNull()?.takeIf { it.isNotBlank() } ?: talker
                runCatching { VoipRecorder.setPeerName(name) }
                    .onFailure { WeLogger.w(TAG, "failed to pass the peer name to native", it) }
                peerResolved = true
                WeLogger.i(TAG, "call peer resolved from the message table: $talker -> $name")
                return true
            }
            Thread.sleep(PEER_LOOKUP_INTERVAL_MS)
        }
        WeLogger.w(TAG, "no call entry in the message table, keeping the plain file name")
        return false
    }

    /** Conversation id of the newest call entry, if WeChat wrote one. */
    private fun recentCallTalker(): String? = runCatching {
        val since = System.currentTimeMillis() / 1_000 - PEER_LOOKUP_WINDOW_SECONDS
        val rows = WeDatabaseApi.executeQuery(
            "SELECT talker, type, createTime FROM message WHERE createTime >= ? ORDER BY createTime DESC LIMIT 20",
            arrayOf<Any>(since),
        )
        WeLogger.i(TAG, "recent messages: " + rows.joinToString { "${it["type"]}:${it["talker"]}" })
        rows.firstOrNull { row ->
            val type = (row["type"] as? Number)?.toInt()
            val talker = row["talker"]?.toString().orEmpty()
            type in CALL_MESSAGE_TYPES && talker.isNotEmpty() && !talker.endsWith("@chatroom")
        }?.get("talker")?.toString()
    }.getOrElse {
        WeLogger.w(TAG, "message table lookup failed", it)
        null
    }

    /**
     * Where the native recorder writes. WeChat runs with a modern target SDK and scoped
     * storage makes the shared root read-only for it (`mkdir` fails with EPERM), so the
     * preferred `/storage/emulated/0/<dir>` is only used when a probe proves it writable.
     * Otherwise recordings go to a staging folder inside the host's own data directory and
     * are handed to MediaStore once finished, which surfaces them as `Download/<dir>`.
     */
    private fun storageDirectory(): Path =
        if (sharedDirectoryWritable()) sharedDirectory() else stagingDirectory()

    private fun sharedDirectory(): Path = KnownPaths.internalStorage / sanitizedDirectoryName()

    private fun stagingDirectory(): Path =
        (KnownPaths.moduleData / "voip_staging").createDirsSafe()

    /** Exact folder recordings are published to when direct writes are unavailable. */
    private fun publishedRelativePath(): String = "Download/${sanitizedDirectoryName()}"

    private fun sharedDirectoryWritable(): Boolean {
        val name = sanitizedDirectoryName()
        writableProbe?.let { if (it.first == name) return it.second }
        val writable = runCatching {
            val directory = sharedDirectory().createDirectories()
            Files.createTempFile(directory, "probe", ".tmp").deleteIfExists()
            true
        }.getOrElse {
            WeLogger.i(TAG, "shared storage root is not writable, publishing via MediaStore")
            false
        }
        writableProbe = name to writable
        return writable
    }

    /**
     * Sweeps the staging folder and moves every settled recording into MediaStore, so the
     * file shows up in a normal file manager even though the process cannot write the
     * shared root itself. Runs only in the fallback case.
     */
    private fun startPublisher() {
        if (publisher != null) return
        publisher = thread(isDaemon = true, name = "voip-publish") {
            while (true) {
                runCatching { publishFinished() }
                    .onFailure { WeLogger.w(TAG, "publishing sweep failed", it) }
                runCatching { Thread.sleep(PUBLISH_INTERVAL_MS) }
            }
        }
    }

    private fun publishFinished() {
        val staging = stagingDirectory().takeIf { it.exists() } ?: return
        val cutoff = System.currentTimeMillis() - PUBLISH_SETTLE_MS
        staging.listDirectoryEntries().forEach { file ->
            val name = file.name
            if (!name.endsWith(".$FORMAT_MP3") && !name.endsWith(".$FORMAT_WAV")) return@forEach
            val modified = runCatching { Files.getLastModifiedTime(file).toMillis() }.getOrDefault(Long.MAX_VALUE)
            if (modified > cutoff) return@forEach
            val key = "$name|${runCatching { Files.size(file) }.getOrDefault(-1L)}|$modified"
            val published = synchronized(publishedKeys) { key in publishedKeys }
            if (!published) {
                if (!publish(file)) return@forEach
                synchronized(publishedKeys) { publishedKeys.add(key) }
                WeLogger.i(TAG, "published $name to ${publishedRelativePath()}")
            }
            // A file the recorder still holds open stays behind until the next sweep retires it.
            if (runCatching { file.deleteIfExists() }.getOrDefault(false)) {
                synchronized(publishedKeys) { publishedKeys.remove(key) }
            }
        }
    }

    private fun publish(file: Path): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return runCatching {
            val resolver = HostInfo.application.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(
                    MediaStore.MediaColumns.MIME_TYPE,
                    if (file.name.endsWith(".$FORMAT_MP3")) "audio/mpeg" else "audio/x-wav",
                )
                put(MediaStore.MediaColumns.RELATIVE_PATH, publishedRelativePath())
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
            resolver.openOutputStream(uri)?.use { output ->
                Files.newInputStream(file).use { it.copyTo(output) }
            }
            true
        }.getOrElse {
            WeLogger.w(TAG, "unable to publish ${file.name}", it)
            false
        }
    }

    /** Where the finished files end up, as shown in the settings dialog. */
    private fun locationLabel(): String =
        if (sharedDirectoryWritable()) sharedDirectory().toString()
        else "/storage/emulated/0/${publishedRelativePath()}"

    private fun sanitizedDirectoryName(): String {
        val segments = directoryName
            .replace('\\', '/')
            .split('/')
            .map(String::trim)
            .filter { it.isNotEmpty() && it != "." && it != ".." && !it.contains(':') }
        return segments.joinToString("/").ifEmpty { DEFAULT_DIRECTORY }
    }

    private fun recordings(): List<String> = runCatching {
        if (!sharedDirectoryWritable()) return publishedNames()
        sharedDirectory().listDirectoryEntries()
            .map { it.name }
            .filter { it.endsWith(".$FORMAT_MP3") || it.endsWith(".$FORMAT_WAV") }
            .sortedDescending()
    }.getOrElse {
        WeLogger.w(TAG, "failed to list recordings", it)
        emptyList()
    }

    private fun publishedNames(): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val projection = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.DATE_ADDED,
        )
        val names = mutableListOf<String>()
        HostInfo.application.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            "${MediaStore.MediaColumns.DATE_ADDED} DESC",
        )?.use { cursor ->
            val expected = publishedRelativePath() + "/"
            while (cursor.moveToNext()) {
                val name = cursor.getString(0) ?: continue
                val relative = cursor.getString(1) ?: ""
                if (relative == expected || "$relative/" == expected) names.add(name)
            }
        }
        return names
    }

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var format by remember { mutableStateOf(outputFormat) }
            var directory by remember { mutableStateOf(directoryName) }
            var fileCount by remember { mutableIntStateOf(recordings().size) }
            var latest by remember { mutableStateOf(recordings().firstOrNull()) }
            var installed by remember { mutableStateOf(VoipRecorder.isInstalled()) }

            AlertDialogContent(
                title = { Text(stringResource(R.string.voip_call_recording_title)) },
                text = {
                    SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                        item(key = "format") {
                            DropDownMenuWidget(
                                title = stringResource(R.string.voip_call_recording_format),
                                description = null,
                                value = format,
                                options = listOf(
                                    DropdownOption(FORMAT_MP3, stringResource(R.string.voip_call_recording_format_mp3)),
                                    DropdownOption(FORMAT_WAV, stringResource(R.string.voip_call_recording_format_wav)),
                                ),
                                onValueChange = {
                                    format = it
                                    outputFormat = it
                                    applySettings()
                                },
                            )
                        }
                        item(key = "directory") {
                            TextFieldDialogWidget(
                                title = stringResource(R.string.voip_call_recording_directory),
                                value = directory,
                                onValueChange = {
                                    directory = it
                                    directoryName = it
                                    writableProbe = null
                                    applySettings()
                                    fileCount = recordings().size
                                    latest = recordings().firstOrNull()
                                },
                                dialogTitle = stringResource(R.string.voip_call_recording_directory),
                                confirmLabel = stringResource(R.string.dialog_confirm),
                                dismissLabel = stringResource(R.string.dialog_cancel),
                            )
                        }
                        item(key = "path") {
                            BaseWidget(
                                title = stringResource(R.string.voip_call_recording_location),
                                description = stringResource(
                                    R.string.voip_call_recording_path,
                                    locationLabel(),
                                ),
                            )
                        }
                        item(key = "status") {
                            BaseWidget(
                                title = stringResource(R.string.voip_call_recording_status),
                                description = stringResource(
                                    if (installed) {
                                        R.string.voip_call_recording_status_ready
                                    } else {
                                        R.string.voip_call_recording_status_pending
                                    },
                                ),
                            )
                        }
                        item(key = "files") {
                            val countText = stringResource(R.string.voip_call_recording_files_count, fileCount)
                            val latestName = latest
                            val latestText = latestName?.let {
                                stringResource(R.string.voip_call_recording_latest, it)
                            }
                            BaseWidget(
                                title = stringResource(R.string.voip_call_recording_files),
                                description = if (latestText == null) countText else "$countText\n$latestText",
                            )
                        }
                        item(key = "save_now") {
                            BaseWidget(
                                title = stringResource(R.string.voip_call_recording_save_now),
                                description = stringResource(R.string.voip_call_recording_save_now_description),
                                onClick = {
                                    val saved = runCatching { VoipRecorder.flush() }.getOrDefault(false)
                                    showToast(
                                        context,
                                        localizedVoipString(
                                            if (saved) {
                                                R.string.voip_call_recording_save_requested
                                            } else {
                                                R.string.voip_call_recording_save_idle
                                            },
                                        ),
                                    )
                                },
                            )
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.dialog_close)) }
                },
            )
        }
    }
}

/**
 * Small pill drawn on top of the host call Activity so the user can see whether
 * a recording is actually running. It is added to the Activity's own decor view,
 * which needs no overlay permission and disappears together with the call UI.
 */
private object RecordingHint {

    private var host: Activity? = null
    private var label: TextView? = null
    private var ticker: Handler? = null
    private var startedAt = 0L

    fun show(activity: Activity) {
        // Already attached and still inside the view tree: nothing to do.
        if (host === activity && label?.parent != null) return
        // A failing hint must never break the call UI or the hook that called it.
        runCatching { attach(activity) }
            .onFailure { WeLogger.w("CallRecording", "cannot draw the recording hint", it) }
    }

    private fun attach(activity: Activity) {
        hide(host)

        val density = activity.resources.displayMetrics.density
        val pill = TextView(activity).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            val horizontal = (14 * density).toInt()
            val vertical = (7 * density).toInt()
            setPadding(horizontal, vertical, horizontal, vertical)
            background = GradientDrawable().apply {
                cornerRadius = 18 * density
                setColor(0xCC1F1F1F.toInt())
            }
            text = localizedVoipString(R.string.voip_recording_hint_preparing)
        }

        val decor = activity.window.decorView as? FrameLayout
        if (decor == null) {
            WeLogger.w("CallRecording", "the call decor view is not a FrameLayout, hint skipped")
            return
        }
        // 48 dp under the status bar: below WeChat's own title bar on a normal
        // screen, and over the empty area above the peer name on a call screen.
        @Suppress("DEPRECATION")
        val statusBar = activity.window.decorView.rootWindowInsets?.systemWindowInsetTop ?: 0
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ).apply { topMargin = statusBar + (48 * density).toInt() }
        decor.addView(pill, params)
        WeLogger.i("CallRecording", "recording hint shown on ${activity.javaClass.simpleName}")

        host = activity
        label = pill
        startedAt = SystemClock.elapsedRealtime()

        val handler = Handler(Looper.getMainLooper())
        ticker = handler
        handler.post(object : Runnable {
            override fun run() {
                val view = label ?: return
                val seconds = (SystemClock.elapsedRealtime() - startedAt) / 1000
                view.text = if (VoipRecorder.isInstalled()) {
                    localizedVoipString(
                        R.string.voip_recording_hint_recording,
                        "%02d:%02d".format(seconds / 60, seconds % 60),
                    )
                } else {
                    localizedVoipString(R.string.voip_recording_hint_preparing)
                }
                handler.postDelayed(this, 1_000)
            }
        })
    }

    fun hide(activity: Activity?) {
        ticker?.removeCallbacksAndMessages(null)
        ticker = null
        val view = label
        label = null
        view?.let { (it.parent as? ViewGroup)?.removeView(it) }
        if (host === activity) host = null
    }
}

package dev.ujhhgtg.wekit.utils

/**
 * JNI bridge to the native VoIP recorder.
 *
 * [install] arms the writer thread with the output directory and format; the
 * PCM itself is captured on the Java side from `AudioRecord`/`AudioTrack` and
 * handed over with [pushPcm]. A session starts with the first pushed block and
 * is finalized once the call stops producing audio.
 */
object VoipRecorder {

    /** Arms the recorder and points future recordings at [directory]. */
    external fun install(directory: String, format: String): Boolean

    /**
     * Feeds one captured PCM block. [kind] is 0 for the microphone (uplink) and
     * 1 for the speaker (downlink); the samples are 16-bit mono PCM at the rate
     * the host actually opened the stream, which the mixer infers by itself.
     */
    external fun pushPcm(kind: Int, samples: ShortArray): Boolean

    /** Stops the recorder and finalizes any pending session. */
    external fun uninstall(): Boolean

    /** Finalizes the current session right now instead of waiting for silence. */
    external fun flush(): Boolean

    external fun isInstalled(): Boolean

    /**
     * Names the next saved recording after the call peer, e.g.
     * `20260101_120000_张三.mp3`. Pass an empty string to fall back to
     * `voip_<time>.<ext>`.
     */
    external fun setPeerName(name: String)

    /**
     * Absolute path of the last recording the native mixer finished, or an empty
     * string while none has been produced yet.
     */
    external fun lastSavedFile(): String

    /** Forgets [lastSavedFile] so the next call can be detected again. */
    external fun clearLastSaved()
}

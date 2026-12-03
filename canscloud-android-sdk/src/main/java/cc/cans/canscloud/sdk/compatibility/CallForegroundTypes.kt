package cc.cans.canscloud.sdk.compatibility

import android.content.pm.ServiceInfo

// Determines Android 14+ call foreground-service type masks (pure for unit testing via `Api34Compatibility`). Rules: Ringing calls use `PHONE_CALL` only (while-in-use `MICROPHONE`/`CAMERA` are refused in the background). Live calls use `PHONE_CALL | MICROPHONE` (+ `CAMERA` if video), merging with currently held types while stripping `DATA_SYNC` and unneeded CAMERA. Falls back progressively (full mask -> drop unheld CAMERA -> drop unheld MICROPHONE) to guarantee `PHONE_CALL` application without dropping existing held types.
internal object CallForegroundTypes {
    const val PHONE_CALL = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
    const val MICROPHONE = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    const val CAMERA = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA

    /** The call types in [held] that the calls in progress still use and must not lose. */
    fun typesToKeep(held: Int, ringingOnly: Boolean, isVideoCall: Boolean): Int {
        // 0 = not foreground; negative = FOREGROUND_SERVICE_TYPE_MANIFEST, not a real set.
        if (ringingOnly || held <= 0) return 0
        var keep = held and (PHONE_CALL or MICROPHONE)
        if (isVideoCall) keep = keep or (held and CAMERA)
        return keep
    }

    /** The masks to try, in order, until Android accepts one. Never empty. */
    fun attempts(
        held: Int,
        ringingOnly: Boolean,
        isVideoCall: Boolean,
        hasRecordAudio: Boolean,
        hasCamera: Boolean,
    ): List<Int> {
        if (ringingOnly) return listOf(PHONE_CALL)
        val base = PHONE_CALL or typesToKeep(held, ringingOnly = false, isVideoCall = isVideoCall)
        val withMicrophone = if (hasRecordAudio) base or MICROPHONE else base
        val full = if (isVideoCall && hasCamera) withMicrophone or CAMERA else withMicrophone
        return listOf(full, withMicrophone, base).distinct()
    }

    /** Whether the service lacks a type the calls in progress could get (the first attempt). */
    fun needsRetype(
        held: Int,
        ringingOnly: Boolean,
        isVideoCall: Boolean,
        hasRecordAudio: Boolean,
        hasCamera: Boolean,
    ): Boolean {
        if (held <= 0) return true
        val wanted = attempts(held, ringingOnly, isVideoCall, hasRecordAudio, hasCamera).first()
        return (wanted and held.inv()) != 0
    }

    /** Types only a call needs; still held after the last call ended, they're stale. */
    fun holdsCallOnlyTypes(held: Int): Boolean = held > 0 && (held and (MICROPHONE or CAMERA)) != 0

    fun hex(mask: Int): String = "0x${Integer.toHexString(mask)}"
}

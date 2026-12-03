package cc.cans.canscloud.sdk.compatibility

import cc.cans.canscloud.sdk.compatibility.CallForegroundTypes.CAMERA
import cc.cans.canscloud.sdk.compatibility.CallForegroundTypes.MICROPHONE
import cc.cans.canscloud.sdk.compatibility.CallForegroundTypes.PHONE_CALL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallForegroundTypesTest {
    private val dataSync = 0x01

    private fun attempts(
        held: Int = 0,
        ringingOnly: Boolean = false,
        isVideoCall: Boolean = false,
        hasRecordAudio: Boolean = true,
        hasCamera: Boolean = true,
    ) = CallForegroundTypes.attempts(held, ringingOnly, isVideoCall, hasRecordAudio, hasCamera)

    @Test
    fun audioCall_fromPhoneCallOnly_asksForMicrophoneThenPhoneCall() {
        assertEquals(listOf(PHONE_CALL or MICROPHONE, PHONE_CALL), attempts(held = PHONE_CALL))
    }

    @Test
    fun audioCall_neverCarriesDataSyncOver() {
        // DATA_SYNC held from the keep-alive path made every attempt throw on CANSCall.
        val all = attempts(held = dataSync)
        assertEquals(listOf(PHONE_CALL or MICROPHONE, PHONE_CALL), all)
        all.forEach { assertEquals(0, it and dataSync) }
    }

    @Test
    fun audioCall_doesNotCarryCameraFromAnEarlierVideoCall() {
        val all = attempts(held = PHONE_CALL or MICROPHONE or CAMERA, isVideoCall = false)
        assertEquals(listOf(PHONE_CALL or MICROPHONE), all)
    }

    @Test
    fun videoCall_triesCameraThenFallsBackToPhoneCallAndMicrophone() {
        val all = attempts(held = PHONE_CALL or dataSync, isVideoCall = true)
        assertEquals(
            listOf(PHONE_CALL or MICROPHONE or CAMERA, PHONE_CALL or MICROPHONE, PHONE_CALL),
            all,
        )
    }

    @Test
    fun videoCall_neverDropsCameraItAlreadyHolds() {
        val held = PHONE_CALL or CAMERA
        val all = attempts(held = held, isVideoCall = true)
        assertEquals(listOf(PHONE_CALL or MICROPHONE or CAMERA, PHONE_CALL or CAMERA), all)
        all.forEach { assertEquals(held, it and held) }
    }

    @Test
    fun liveCall_neverDropsMicrophoneItAlreadyHolds() {
        // RECORD_AUDIO revoked mid-call: keep what's held rather than downgrade.
        val held = PHONE_CALL or MICROPHONE
        attempts(held = held, hasRecordAudio = false).forEach { assertEquals(held, it and held) }
    }

    @Test
    fun liveCall_withoutRecordAudio_stillAppliesPhoneCall() {
        assertEquals(listOf(PHONE_CALL), attempts(held = 0, hasRecordAudio = false))
    }

    @Test
    fun videoCall_withoutCameraPermission_asksForNoCamera() {
        assertEquals(listOf(PHONE_CALL or MICROPHONE, PHONE_CALL), attempts(isVideoCall = true, hasCamera = false))
    }

    @Test
    fun ringingOnly_asksForPhoneCallOnly() {
        // while-in-use types are refused in the background, and a refused mask applies nothing.
        assertEquals(listOf(PHONE_CALL), attempts(ringingOnly = true, isVideoCall = true))
        assertEquals(listOf(PHONE_CALL), attempts(held = dataSync, ringingOnly = true))
    }

    @Test
    fun manifestTypeIsNotTreatedAsHeldTypes() {
        assertEquals(0, CallForegroundTypes.typesToKeep(-1, ringingOnly = false, isVideoCall = true))
    }

    @Test
    fun needsRetype_whenMicrophoneMissing() {
        assertTrue(CallForegroundTypes.needsRetype(PHONE_CALL, false, false, true, true))
        assertFalse(CallForegroundTypes.needsRetype(PHONE_CALL or MICROPHONE, false, false, true, true))
    }

    @Test
    fun needsRetype_whenCallTurnsToVideoWhileMicrophoneHeld() {
        // The old early return on "holds MICROPHONE" skipped CAMERA for a voice call upgraded to video.
        assertTrue(CallForegroundTypes.needsRetype(PHONE_CALL or MICROPHONE, false, true, true, true))
    }

    @Test
    fun needsRetype_whenNotForeground() {
        assertTrue(CallForegroundTypes.needsRetype(0, true, false, true, true))
    }

    @Test
    fun needsRetype_ringingWithPhoneCallHeld_isFalse() {
        assertFalse(CallForegroundTypes.needsRetype(PHONE_CALL, true, false, true, true))
        assertTrue(CallForegroundTypes.needsRetype(dataSync, true, false, true, true))
    }

    @Test
    fun holdsCallOnlyTypes() {
        assertTrue(CallForegroundTypes.holdsCallOnlyTypes(PHONE_CALL or MICROPHONE))
        assertTrue(CallForegroundTypes.holdsCallOnlyTypes(PHONE_CALL or CAMERA))
        assertFalse(CallForegroundTypes.holdsCallOnlyTypes(PHONE_CALL))
        assertFalse(CallForegroundTypes.holdsCallOnlyTypes(dataSync))
        assertFalse(CallForegroundTypes.holdsCallOnlyTypes(-1))
    }
}

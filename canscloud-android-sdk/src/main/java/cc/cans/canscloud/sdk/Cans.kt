package cc.cans.canscloud.sdk

import android.app.Activity
import android.content.Context
import android.os.Vibrator
import cc.cans.canscloud.sdk.callback.CansListenerStub
import cc.cans.canscloud.sdk.callback.CansRegisterAccountListenerStub
import cc.cans.canscloud.sdk.callback.CansRegisterListenerStub
import cc.cans.canscloud.sdk.core.CoreContextSDK
import cc.cans.canscloud.sdk.core.CorePreferences
import cc.cans.canscloud.sdk.core.CoreService
import cc.cans.canscloud.sdk.data.GroupedCallLogData
import cc.cans.canscloud.sdk.models.CallModel
import cc.cans.canscloud.sdk.models.CallState
import cc.cans.canscloud.sdk.models.CansTransport
import cc.cans.canscloud.sdk.models.RegisterState
import cc.cans.canscloud.sdk.models.SessionStatus
import cc.cans.canscloud.sdk.okta.models.SignInOKTAResponseData
import org.linphone.core.Call
import org.linphone.core.ChatRoom
import org.linphone.core.Conference
import org.linphone.core.Core

interface Cans {

    var core: Core

    var callCans: Call

    var mVibrator: Vibrator

    val callState: CallState

    var corePreferences: CorePreferences

    var context: Context

    var conferenceCore: Conference

    var coreContext: CoreContextSDK

    var coreService: CoreService

    var appName: String

    val account: String

    val username: String

    val domain: String

    val port: String

    val proxy: String

    val defaultStateRegister: RegisterState

    val destinationRemoteAddress: String

    val destinationUsername: String

    val lastOutgoingCallLog: String

    val durationTime: Int?

    val startDateCall: Int

    val missedCallsCount: Int

    val countCalls: Int

    val isBluetoothDevices : Boolean

    val isMicState: Boolean

    val isSpeakerState: Boolean

    val isBluetoothState: Boolean

    val isBluetoothAudioRouteAvailable: Boolean

    val isHeadsetState: Boolean

    val wasBluetoothPreviouslyAvailable: Boolean

    val missedCallLogs:ArrayList<GroupedCallLogData>

    val isInConference: Boolean

    val isMeConferenceFocus : Boolean

    fun config(context: Context, appName: String)

    fun register(
        username: String,
        password: String,
        domain: String,
        port: String,
        transport: CansTransport
    )

    fun refreshRegister()

    fun getCallLog(): ArrayList<CallModel>

    fun registerAccount(username: String, password: String, domain: String)

    fun requestPermissionPhone(activity: Activity)

    fun requestPermissionAudio(activity: Activity)

    fun enableTelecomManager(activity: Activity)

    fun checkTelecomManagerPermissions(activity: Activity)

    fun removeAccountAll()

    /**
     * Removes the account at [index]. A registered account unregisters first and stays in
     * `core.accountList` as the default (still receiving calls) for up to 11 s.
     * Re-read accounts only after `CoreListener.onAccountRemoved` or CLEARED.
     * Repeat calls while pending are ignored. Matches iOS `removeAccountAtIndex:`.
     */
    fun removeAccount(index: Int)

    fun startCall(addressToCall: String)

    fun terminateCall()

    fun pause(index: Int, addressToCall: String)

    fun resume(index: Int, addressToCall: String)

    fun terminate(index: Int, addressToCall: String)

    fun terminateAllCalls()

    fun startAnswerCall()

    fun accountList(): ArrayList<String>

    fun defaultAccount(index: Int, phoneNumber: String)

    fun updateAudioRelated()

    fun updateAudioRoutesState()

    fun toggleSpeaker()

    fun toggleMuteMicrophone()

    fun forceEarpieceAudioRoute()

    fun routeAudioToBluetooth()

    fun routeAudioToHeadset()

    fun routeAudioToSpeaker()

    fun audioDevicesListUpdated()

    fun isCallLogMissed(): Boolean

    fun isPauseState() : Boolean

    fun isOutgoingState() : Boolean

    fun callLogsAll(): ArrayList<GroupedCallLogData>

    fun updateMissedCallLogs()

    fun addCansCallListener(listener: CansListenerStub)

    fun removeCansCallListener(listener: CansListenerStub)

    fun addCansRegisterListener(listener: CansRegisterListenerStub)

    fun removeCansRegisterListener(listener: CansRegisterListenerStub)

    fun addCansRegisterAccountListener(indexAccount: Int, listener: CansRegisterAccountListenerStub)

    fun removeCansRegisterAccountListener(listener: CansRegisterAccountListenerStub)

    fun removeAllListener()

    fun transferNow(phoneNumber: String) : Boolean

    fun askFirst(phoneNumber: String) : Boolean

    fun dtmfKey(key: String)

    fun mergeCallsIntoConference()

    fun splitConference()

    fun removeInvalidProxyConfig()

    fun signInOKTADomain(apiURL: String, domain: String, activity: Activity, onResult: (Int) -> Unit)

    fun signOutOKTADomain(activity: Activity,callback: (Boolean) -> Unit)

    fun isSignInOKTANotConnected() : Boolean

    fun checkSessionOKTAExpire(activity: Activity,callback: (Boolean) -> Unit)

    fun fetchSignInOKTA(apiURL: String, callback: (SignInOKTAResponseData?) -> Unit)

    fun registerSIPBcrypt(
        username: String,
        password: String,
        domain: String,
        port: String,
        transport: CansTransport
    )

    fun getDurationByAddress(address: String): Int

    fun isConferenceInitialized(): Boolean

    fun forceSetPasswordBcrypt(
        domainId: String,
        userId: String,
        token: String,
        newPassword: String,
        callback: (Boolean, String?) -> Unit
    )

    fun registerAccountV3Bcrypt(username: String, password: String, domain: String, apiURL: String)

    fun configureChatSettings(username: String?)

    fun getOrCreateChatRoom(peerUri: String): ChatRoom?

    fun sendTextMessage(peerUri: String, text: String)

    fun sendImageMessage(peerUri: String, filePath: String)

    fun updateCurrentLoginTypeFromAccount()

    fun checkSessionCansLogin(callback: (SessionStatus) -> Unit)

    fun deleteMessage(peerUri: String, msgId: String)

    // ----- START : add for Video Call
    fun makeVideoCall(number: String) {
        throw UnsupportedOperationException("Video calling is not supported by this Cans implementation.")
    }

    fun acceptVideoCall() {
        throw UnsupportedOperationException("Video calling is not supported by this Cans implementation.")
    }

    fun switchCamera() {
        throw UnsupportedOperationException("Video calling is not supported by this Cans implementation.")
    }

    fun updateVideoWindows(remoteView: Any?, localPreview: Any?) {
        throw UnsupportedOperationException("Video calling is not supported by this Cans implementation.")
    }

    fun enableVideoSettings(enabled: Boolean) {
        throw UnsupportedOperationException("Video calling is not supported by this Cans implementation.")
    }

    fun resumeRegistration() {
        throw UnsupportedOperationException("Registration resumption is not supported by this Cans implementation.")
    }

    fun getSignInUser(sipAddress: String): String? = null
}

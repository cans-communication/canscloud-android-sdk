package cc.cans.canscloud.sdk

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Vibrator
import android.util.Base64
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.annotation.WorkerThread
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import cc.cans.canscloud.data.AESFactory
import cc.cans.canscloud.data.ProvisioningData
import cc.cans.canscloud.data.ProvisioningInterceptor
import cc.cans.canscloud.data.ProvisioningResult
import cc.cans.canscloud.data.ProvisioningService

import cc.cans.canscloud.sdk.bcrypt.LoginBcryptManager
import cc.cans.canscloud.sdk.bcrypt.models.sipAccountIdentity
import cc.cans.canscloud.sdk.callback.CansListenerStub
import cc.cans.canscloud.sdk.callback.CansRegisterAccountListenerStub
import cc.cans.canscloud.sdk.callback.CansRegisterListenerStub
import cc.cans.canscloud.sdk.compatibility.Compatibility
import cc.cans.canscloud.sdk.core.CoreContextSDK
import cc.cans.canscloud.sdk.core.CoreContextSDK.Companion.cansCenter
import cc.cans.canscloud.sdk.core.CorePreferences
import cc.cans.canscloud.sdk.core.CoreService
import cc.cans.canscloud.sdk.data.GroupedCallLogData
import cc.cans.canscloud.sdk.models.AudioRoute
import cc.cans.canscloud.sdk.models.CallModel
import cc.cans.canscloud.sdk.models.CallState
import cc.cans.canscloud.sdk.models.CansTransport
import cc.cans.canscloud.sdk.models.ConferenceState
import cc.cans.canscloud.sdk.models.HistoryModel
import cc.cans.canscloud.sdk.models.RegisterState
import cc.cans.canscloud.sdk.models.SessionStatus
import cc.cans.canscloud.sdk.okta.models.LogInType
import cc.cans.canscloud.sdk.okta.models.SignIn
import cc.cans.canscloud.sdk.okta.models.SignInOKTAResponseData
import cc.cans.canscloud.sdk.okta.repository.OKTARepository
import cc.cans.canscloud.sdk.okta.service.OktaWebAuth
import cc.cans.canscloud.sdk.okta.service.OktaWebAuth.Companion.webAuth
import cc.cans.canscloud.sdk.telecom.TelecomHelper
import cc.cans.canscloud.sdk.utils.AudioRouteUtils
import cc.cans.canscloud.sdk.utils.CansUtils
import cc.cans.canscloud.sdk.utils.PermissionHelper
import cc.cans.canscloud.sdk.utils.SecureUtils
import cc.cans.canscloud.sdk.utils.TimestampUtils
import com.google.gson.Gson
import com.okta.oidc.AuthenticationPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import org.linphone.core.Account
import org.linphone.core.AccountCreator
import org.linphone.core.AccountListenerStub
import org.linphone.core.Address
import org.linphone.core.AudioDevice
import org.linphone.core.Call
import org.linphone.core.CallLog
import org.linphone.core.ChatMessage
import org.linphone.core.ChatMessageListenerStub
import org.linphone.core.ChatRoom
import org.linphone.core.Conference
import org.linphone.core.ConferenceListenerStub
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.Factory
import org.linphone.core.LogCollectionState
import org.linphone.core.LogLevel
import org.linphone.core.MediaEncryption
import org.linphone.core.Participant
import org.linphone.core.ProxyConfig
import org.linphone.core.RegistrationState
import org.linphone.core.TransportType
import org.linphone.core.tools.compatibility.DeviceUtils
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File
import java.util.Locale

data class Notifiable(val notificationId: Int) {
    var remoteAddress: String? = null
}

class CansCenter : Cans {
    companion object {
        const val DEFAULT_FILE_TRANSFER_SERVER = "https://files.linphone.org/http-file-transfer-server/hft.php"

        /** Max wait for unregister confirmation before [removeAccount] removes anyway. */
        private const val ACCOUNT_UNREGISTER_TIMEOUT_MS = 8000L
        private const val ACCOUNT_UNREGISTER_GRACE_MS = 3000L
    }

    override lateinit var core: Core
    override lateinit var callCans: Call
    override lateinit var mVibrator: Vibrator
    override lateinit var callState: CallState
    override var coreService = CoreService()
    override var appName: String = ""
    var audioRoutesEnabled: Boolean = false
    var destinationCall: String = ""
    private var TAG = "CansCenter"
    private lateinit var accountDefault: Account
    private lateinit var accountCreator: AccountCreator

    override lateinit var coreContext: CoreContextSDK
    private var proxyConfigToCheck: ProxyConfig? = null
    private val sdkScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate
    )
    private val sdkBackgroundScope = CoroutineScope(Dispatchers.IO)
    private val configureChatMutex = Mutex()
    private var EVENT_SIP_NOT_LINKED = "SIP_NOT_LINKED"
    private var EVENT_PASSWORD_RESET = "PASSWORD_RESET_REQUIRED"

    @SuppressLint("StaticFieldLeak")
    override lateinit var corePreferences: CorePreferences

    @SuppressLint("StaticFieldLeak")
    override lateinit var context: Context
    private var audioManager: AudioManager? = null

    private val notificationManager: NotificationManagerCompat by lazy {
        NotificationManagerCompat.from(context)
    }

    private var listeners = mutableListOf<CansListenerStub>()
    private var registerListeners = mutableListOf<CansRegisterListenerStub>()
    private var registerAccountListeners = mutableListOf<CansRegisterAccountListenerStub>()

    override val missedCallLogs = ArrayList<GroupedCallLogData>()

    override lateinit var conferenceCore: Conference

    override var isInConference: Boolean = false

    override var isMeConferenceFocus: Boolean = false

    override val account: String
        get() {
            core.defaultAccount?.params?.identityAddress?.let {
                return "${it.username}@${it.domain}:${it.port}"
            }
            return ""
        }

    override val username: String
        get() {
            core.defaultAccount?.params?.identityAddress?.let {
                return "${it.username}"
            }
            return ""
        }


    override val domain: String
        get() {
            core.defaultAccount?.params?.identityAddress?.let {
                return "${it.domain}"
            }
            return ""
        }

    override val port: String
        get() {
            core.defaultAccount?.params?.identityAddress?.let {
                return "${it.port}"
            }
            return ""
        }

    override val proxy: String
        get() {
            core.defaultAccount?.params?.serverAddress?.asStringUriOnly()?.let {
                return it
            }
            return ""
        }

    override val defaultStateRegister: RegisterState
        get() {
            val state: RegistrationState
            val defaultAccount = cansCenter().core.defaultAccount
            if (defaultAccount != null) {
                state = defaultAccount.state

                // Map the known states explicitly; `else` stays the failure catch-all.
                // Progress/Refreshing used to fall into that `else` and read as FAIL,
                // so this property reported a failure on every healthy re-REGISTER.
                return when (state) {
                    RegistrationState.Ok -> RegisterState.OK
                    RegistrationState.None -> RegisterState.NONE
                    RegistrationState.Cleared -> RegisterState.CLEARED
                    RegistrationState.Progress,
                    RegistrationState.Refreshing -> RegisterState.PROGRESS

                    else -> RegisterState.FAIL
                }
            }
            return RegisterState.NONE
        }

    override val destinationRemoteAddress: String
        get() = callCans.remoteAddress.asStringUriOnly()

    override val destinationUsername: String
        get() = destinationCall

    override val lastOutgoingCallLog: String
        get() {
            val callLog = core.lastOutgoingCallLog
            if (callLog != null) {
                return CansUtils.getDisplayableAddress(callLog.remoteAddress).substringBefore("@")
                    .substringAfter("sip:")
            }
            return ""
        }

    override val durationTime: Int
        get() {
            if (core.callsNb == 0) return 0

            if (isInConference) {
                return core.calls.maxOfOrNull { it.duration } ?: 0
            }

            return core.currentCall?.duration ?: 0
        }

    override val startDateCall: Int
        get() = core.currentCall?.callLog?.startDate?.toInt() ?: 0

    override val missedCallsCount: Int
        get() = core.missedCallsCount

    override val countCalls: Int
        get() = core.callsNb

    override val isBluetoothDevices: Boolean
        get() = cansCenter().core.extendedAudioDevices.any {
            it.type == AudioDevice.Type.Bluetooth
        }

    override val wasBluetoothPreviouslyAvailable: Boolean
        get() = audioRoutesEnabled

    override val isMicState: Boolean
        get() = !core.isMicEnabled

    override val isSpeakerState: Boolean
        get() {
            return try {
                when {
                    // No active calls
                    core.callsNb == 0 -> false

                    // In conference and conference is initialized
                    isInConference && ::conferenceCore.isInitialized -> {
                        AudioRouteUtils.isSpeakerRouteForCall(core.currentCall)
                    }

                    // Regular call (not in conference)
                    core.currentCall != null -> {
                        AudioRouteUtils.isSpeakerRouteForCall(core.currentCall)
                    }

                    // Fallback
                    else -> AudioRouteUtils.isSpeakerAudioRouteCurrentlyUsed()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error checking speaker state: ${e.message}", e)
                false
            }
        }

    override val isBluetoothState: Boolean
        get() = AudioRouteUtils.isBluetoothAudioRouteCurrentlyUsed()

    override val isBluetoothAudioRouteAvailable: Boolean
        get() = AudioRouteUtils.isBluetoothAudioRouteAvailable()

    override val isHeadsetState: Boolean
        get() = AudioRouteUtils.isHeadsetAudioRouteAvailable()

    private var accountToDelete: Account? = null

    /**
     * Accounts [removeAccount] has asked to unregister and that are still in the Core: removed for
     * good by [finishAccountRemoval] on Cleared / Failed, or after [ACCOUNT_UNREGISTER_TIMEOUT_MS].
     * A set, not one slot, so removing two accounts in a row doesn't lose the first.
     */
    private val accountsPendingRemoval = mutableSetOf<Account>()

    private val accountsRetriedForRemoval = mutableSetOf<Account>()

    private var currentAudioRoute: AudioRoute = AudioRoute.EARPIECE_OR_HEADSET

    private var lastRemoteCameraOnState: Boolean? = null

    private val accountListener: AccountListenerStub = object : AccountListenerStub() {
        override fun onRegistrationStateChanged(
            account: Account,
            state: RegistrationState,
            message: String
        ) {
            Log.i("[$TAG: onRegistrationStateChanged]", "Registration state is $state: $message")
            if (state == RegistrationState.Cleared && account == accountToDelete) {
                // finishAccountRemoval tells registerAccountListeners (CLEARED). Posted: no Core
                // changes inside a Core callback.
                postFinishAccountRemoval(account)
            } else {
                if (state == RegistrationState.Ok) {
                    registerAccountListeners.forEach {
                        it.onRegistration(
                            RegisterState.OK,
                            message
                        )
                    }
                } else if (state == RegistrationState.Failed) {
                    registerAccountListeners.forEach {
                        it.onRegistration(
                            RegisterState.FAIL,
                            message
                        )
                    }
                }
            }
        }
    }

    private var coreListenerStub = object : CoreListenerStub() {
        override fun onAccountRegistrationStateChanged(
            core: Core,
            account: Account,
            state: RegistrationState?,
            message: String
        ) {
            Log.i("[$TAG: onAccount]", "Registration state is $state: $message")
            // The unregister [removeAccount] started has ended: now remove the account. Here, not
            // only in accountListener, which is attached to one account (Account Settings) only.
            if (accountsPendingRemoval.contains(account)) {
                if (state == RegistrationState.Failed && account.params.isRegisterEnabled &&
                    !accountsRetriedForRemoval.contains(account)
                ) {
                    // The REGISTER (or refresh) in flight at removeAccount failed, so no unregister
                    // went out, yet the server may still hold the binding from an earlier Ok or a
                    // 200 OK that was lost. Send one more REGISTER: Ok then unregisters (below);
                    // another Failed removes. The timeout in removeAccount still bounds it.
                    Log.w("[Account Removal]", "${account.params.identityAddress?.asString()} failed while registering, retrying once to unregister")
                    sdkScope.launch(Dispatchers.Main) {
                        try {
                            if (accountsPendingRemoval.contains(account) && accountsRetriedForRemoval.add(account)) {
                                account.refreshRegister()
                            }
                        } catch (e: Exception) {
                            Log.e("[Account Removal]", "Retry register failed: ${e.message}")
                        }
                    }
                } else if (state == RegistrationState.Cleared || state == RegistrationState.Failed) {
                    postFinishAccountRemoval(account)
                } else if (state == RegistrationState.Ok) {
                    // The REGISTER that was in flight when removeAccount ran has ended: unregister now.
                    // Posted out of this callback: setting Account.params from inside a Core
                    // listener, right after registration, can SIGSEGV in Core::setSpecs.
                    // Dispatchers.Main (not sdkScope's Main.immediate) so it really runs later.
                    sdkScope.launch(Dispatchers.Main) {
                        if (accountsPendingRemoval.contains(account)) unregisterForRemoval(account)
                    }
                }
            }
            if (state == RegistrationState.Ok || state == RegistrationState.Cleared) {
                updateCurrentLoginTypeFromAccount()
            }

            // The ongoing (post-login) registration feed. Report the real state:
            // it used to publish RegisterState.OK for *every* transition, so a
            // Failed re-REGISTER — say, after a Domain or SIP Proxy edit — read as
            // "registered".
            //
            // Gating on defaultAccount mirrors the iOS guard: a FAIL from a
            // non-default account being deregistered must not overwrite the badge
            // while the default account is still OK.
            if (accountsPendingRemoval.contains(account)) {
                // Being removed: the host must not show it as registered (its in-flight REGISTER can
                // still end Ok). The next default reports once finishAccountRemoval refreshes it.
            } else if (account == core.defaultAccount) {
                // Progress/Refreshing map to PROGRESS instead of being dropped: an
                // unreachable proxy takes ~32s to fail over UDP (SIP Timer F), and
                // swallowing the transition left the badge on a stale "Registered"
                // that whole time. Consumers that care only about terminal states
                // already guard on OK/FAIL explicitly.
                val mapped = when (state) {
                    RegistrationState.Ok -> RegisterState.OK
                    RegistrationState.Failed -> RegisterState.FAIL
                    RegistrationState.Cleared -> RegisterState.CLEARED
                    RegistrationState.None -> RegisterState.NONE
                    RegistrationState.Progress,
                    RegistrationState.Refreshing -> RegisterState.PROGRESS

                    else -> null
                }
                if (mapped != null) {
                    registerListeners.forEach { it.onUpdateAccountRegistration(mapped, message) }
                }
            } else if (core.accountList.isEmpty()) {
                registerListeners.forEach {
                    it.onUpdateAccountRegistration(
                        RegisterState.NONE,
                        message
                    )
                }
            }
        }

        override fun onRegistrationStateChanged(
            core: Core,
            cfg: ProxyConfig,
            state: RegistrationState,
            message: String,
        ) {
            // Log the state this callback was handed. It used to log
            // defaultStateRegister — a different value, read back off the account —
            // which made healthy Progress transitions read as "FAIL" in logcat.
            Log.i("$TAG: onRegistration", "Registration state is $state: $message")
            // proxyConfigToCheck is assigned only inside an explicit login flow and
            // never restored on process start, so a cold launch with a saved
            // account leaves it null — this callback then dropped every state
            // change for the life of the process. Fall back to the default proxy
            // config so post-login transitions still reach listeners.
            val isTrackedConfig = if (proxyConfigToCheck != null) {
                cfg == proxyConfigToCheck
            } else {
                cfg == core.defaultProxyConfig
            }
            if (isTrackedConfig) {
                Log.i(TAG, "[Account Login] Registration state is $state: $message")
                if (state == RegistrationState.Ok) {
                    registerListeners.forEach { it.onRegistration(RegisterState.OK, message) }
                } else if (state == RegistrationState.Failed) {
                    registerListeners.forEach { it.onRegistration(RegisterState.FAIL, message) }
                }
            }
        }

        /** Placed/talking call states only: excludes ringing (ringtone uses the ringer), push placeholders, and ended. */
        private val callAudioStates = setOf(
            Call.State.OutgoingInit,
            Call.State.OutgoingProgress,
            Call.State.OutgoingRinging,
            Call.State.OutgoingEarlyMedia,
            Call.State.EarlyUpdating,
            Call.State.EarlyUpdatedByRemote,
            Call.State.Connected,
            Call.State.StreamsRunning,
            Call.State.Pausing,
            Call.State.Paused,
            Call.State.PausedByRemote,
            Call.State.Resuming,
            Call.State.Updating,
            Call.State.UpdatedByRemote,
        )

        /**
         * Tear down call audio (SCO off, MODE_NORMAL) only after the last call ends.
         * Otherwise a remaining call (add call, answered call waiting) is left in MODE_NORMAL: quiet mic,
         * earpiece route lost. Some devices report isBluetoothScoOn true without Bluetooth.
         */
        private fun releaseCallAudioIfNoOtherCall(core: Core, endedCall: Call) {
            val otherCallLive = core.calls.any { it != endedCall && it.state in callAudioStates }
            if (otherCallLive) {
                Log.i(TAG, "[CallAudio] call ended beside a live call, keeping call audio mode")
                return
            }
            if (audioManager?.isBluetoothScoOn == true) {
                audioManager?.stopBluetoothSco()
                audioManager?.isBluetoothScoOn = false
                audioManager?.mode = AudioManager.MODE_NORMAL
            }
        }

        override fun onCallStateChanged(
            core: Core,
            call: Call,
            state: Call.State?,
            message: String
        ) {
            callCans = call
            destinationCall = call.remoteAddress.username ?: ""

            Log.w(TAG, "onCallStateChanged $state : $message")

            when (state) {
                Call.State.OutgoingInit, Call.State.Connected, Call.State.StreamsRunning -> {
                    coreContext.notificationsManager.startActiveCallForeground()
                }

                else -> {}
            }

            when (state) {
                Call.State.IncomingEarlyMedia, Call.State.IncomingReceived -> {
                    Log.w(TAG, "Call.State.IncomingEarlyMedia, Call.State.IncomingReceived")
                    // Only vibrate on IncomingReceived; IncomingEarlyMedia fires first for the
                    // same call and would trigger a second vibration that MIUI throttles.
                    if (state == Call.State.IncomingReceived) {
                        val loginType = corePreferences.loginInfo.logInType
                        if (!loginType.isNullOrEmpty()) {
                            vibrator()
                        }
                    }
                }

                Call.State.StreamsRunning, Call.State.Updating, Call.State.UpdatedByRemote -> {
                    mVibrator.cancel()

                    // Skip during Updating: remoteParams reflects mid-negotiation SDP which may
                    // temporarily read a stale direction, causing a spurious isRemoteCameraOn=false
                    // event that would hide the remote view and trigger a setRemoteVideoWindow
                    // re-bind, clearing Linphone's render buffer (black flash).
                    if (state != Call.State.Updating) {
                        val remoteParams = call.remoteParams
                        val isRemoteCameraOn = remoteParams?.isVideoEnabled == true &&
                                (remoteParams.videoDirection == org.linphone.core.MediaDirection.SendRecv ||
                                        remoteParams.videoDirection == org.linphone.core.MediaDirection.SendOnly)

                        // Only fire when value changed — prevents React from toggling display:none
                        // on the remote TextureView (and losing nativeVideoWindowId) during our own
                        // direction-only re-INVITEs where the remote camera state is unchanged.
                        if (isRemoteCameraOn != lastRemoteCameraOnState) {
                            Log.d(
                                TAG,
                                "onRemoteVideoStateChanged: $isRemoteCameraOn (was $lastRemoteCameraOnState, state=$state)"
                            )
                            lastRemoteCameraOnState = isRemoteCameraOn
                            listeners.forEach { it.onRemoteVideoStateChanged(isRemoteCameraOn) }
                        }
                    }

                    if (AudioRouteUtils.isBluetoothAudioRouteAvailable()) {
                        Log.i(TAG, "[Auto-Route] StreamsRunning: Enforcing Bluetooth")

                        AudioRouteUtils.routeAudioToBluetooth(call)
                        currentAudioRoute = AudioRoute.BLUETOOTH

                        try {
                            audioManager?.mode = AudioManager.MODE_IN_COMMUNICATION
                            if (!audioManager!!.isBluetoothScoOn) {
                                audioManager?.startBluetoothSco()
                                audioManager?.isBluetoothScoOn = true
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error enforcing SCO: ${e.message}")
                        }

                    } else {
                        when (currentAudioRoute) {
                            AudioRoute.SPEAKER -> {
                                AudioRouteUtils.routeAudioToSpeaker(call)
                            }

                            AudioRoute.EARPIECE_OR_HEADSET -> {
                                if (AudioRouteUtils.isHeadsetAudioRouteAvailable()) {
                                    AudioRouteUtils.routeAudioToHeadset(call)
                                } else {
                                    AudioRouteUtils.routeAudioToEarpiece(call)
                                }
                            }

                            AudioRoute.BLUETOOTH -> {
                                AudioRouteUtils.routeAudioToEarpiece(call)
                                currentAudioRoute = AudioRoute.EARPIECE_OR_HEADSET
                            }
                        }
                    }
                }

                Call.State.Error -> {
                    lastRemoteCameraOnState = null
                    updateMissedCallLogs()
                    releaseCallAudioIfNoOtherCall(core, call)
                    mVibrator.cancel()

                    setListenerCall(CallState.Error)
                }

                Call.State.End -> {
                    lastRemoteCameraOnState = null
                    updateMissedCallLogs()
                    releaseCallAudioIfNoOtherCall(core, call)
                    mVibrator.cancel()
                }

                Call.State.Released -> {
                    lastRemoteCameraOnState = null
                }

                else -> {
                }
            }

            if (state != null) {
                setListenerCall(mapStatusCall(state))
            }
        }

        override fun onLastCallEnded(core: Core) {
            super.onLastCallEnded(core)
            Log.w("CansSDK: onLastCallEnded:", "")
            if (!core.isMicEnabled) {
                Log.w("[CansSDK]", "Mic was muted in Core, enabling it back for next call")
                core.isMicEnabled = true
            }
            mVibrator.cancel()
            listeners.forEach { it.onLastCallEnded() }
        }

        override fun onAudioDeviceChanged(core: Core, audioDevice: AudioDevice) {
            AudioRouteUtils.isSpeakerAudioRouteCurrentlyUsed()
            AudioRouteUtils.isBluetoothAudioRouteCurrentlyUsed()
            AudioRouteUtils.syncCurrentRouteFromCore()
            listeners.forEach { it.onAudioDeviceChanged() }
        }

        override fun onAudioDevicesListUpdated(core: Core) {
            Log.i("[CansSDK Controls]", "Audio devices list updated")
            audioDevicesListUpdated()
            listeners.forEach { it.onAudioDevicesListUpdated() }
        }

        override fun onConferenceStateChanged(
            core: Core,
            conference: Conference,
            state: Conference.State,
        ) {
            Log.i("[Conference VM]", " Conference state changed: $state")
            if (state == Conference.State.Instantiated) {
                conference.addListener(conferenceListener)
                listeners.forEach { it.onConferenceState(ConferenceState.Instantiated) }
            } else if (state == Conference.State.Created) {
                isMeConferenceFocus = conference.me.isFocus
                listeners.forEach { it.onConferenceState(ConferenceState.Created) }
            } else if (state == Conference.State.Terminated || state == Conference.State.TerminationFailed) {
                conference.removeListener(conferenceListener)
                isInConference = false
                listeners.forEach { it.onConferenceState(ConferenceState.Terminated) }
            }
        }

        override fun onMessageReceived(core: Core, chatRoom: ChatRoom, message: ChatMessage) {
            val sender = chatRoom.peerAddress
            val local = core.defaultAccount?.params?.identityAddress

            if (local != null && sender.username == local.username) {
                return
            }

            Log.d(TAG, "Received text from ${sender.username}")
        }
    }

    private val conferenceListener = object : ConferenceListenerStub() {
        @WorkerThread
        override fun onParticipantAdded(conference: Conference, participant: Participant) {
            if (conference.isMe(participant.address)) {
                Log.i("[Conference VM]", "Entered conference")
            } else {
                Log.i("[Conference VM]", " Participant added")
                conferenceCore = conference
                isInConference = conference.participantList.isNotEmpty()
            }
        }

        override fun onParticipantRemoved(conference: Conference, participant: Participant) {
            if (conference.isMe(participant.address)) {
                Log.i("[Conference VM]", "Left conference")
            } else {
                Log.i("[Conference VM]", "Participant removed")
                conferenceCore = conference
                isInConference = conference.participantList.isNotEmpty()

                val participants = conferenceCore.participantList
                Log.i("callingLogs1: SP2", "${participants.size}")
            }
        }

        override fun onParticipantAdminStatusChanged(
            conference: Conference,
            participant: Participant,
        ) {
            Log.i("[Conference VM]", "Participant admin status changed")
            conferenceCore = conference
            isInConference = conference.participantList.isNotEmpty()
        }

    }

    private fun mapStatusCall(state: Call.State): CallState {
        return when (state) {
            Call.State.IncomingEarlyMedia, Call.State.IncomingReceived -> CallState.IncomingCall
            Call.State.OutgoingInit -> CallState.StartCall
            Call.State.OutgoingProgress, Call.State.OutgoingEarlyMedia -> CallState.CallOutgoing
            Call.State.StreamsRunning, Call.State.Updating, Call.State.UpdatedByRemote -> CallState.StreamsRunning
            Call.State.Connected -> CallState.Connected
            Call.State.Paused, Call.State.Pausing, Call.State.PausedByRemote -> CallState.Pause
            Call.State.Resuming -> CallState.Resuming
            Call.State.Error -> CallState.Error
            Call.State.End -> CallState.CallEnd
            Call.State.Released -> CallState.MissCall
            else -> CallState.Unknown
        }
    }

    override fun getCallLog(): ArrayList<CallModel> {
        val list: ArrayList<CallModel> = arrayListOf()
        val calls = cansCenter().core.calls.toList()
        calls.mapTo(list) { call ->
            CallModel(
                call.callLog.callId.orEmpty(),
                call.remoteAddress.username.orEmpty(),
                call.remoteAddress.displayName.orEmpty(),
                call.state == Call.State.Paused,
                mapStatusCall(call.state),
                call.duration.toString()
            )
        }

        return list
    }

    private fun setListenerCall(callState: CallState) {
        Log.i("setListenerCall: ", "$callState")
        this.callState = callState
        listeners.forEach { it.onCallState(callState) }
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    override fun config(
        context: Context,
        appName: String
    ) {
        this.context = context
        this.appName = appName

        Factory.instance().setLogCollectionPath(context.filesDir.absolutePath)
        Factory.instance().enableLogCollection(LogCollectionState.Enabled)

        corePreferences = CorePreferences(context)
        corePreferences.copyAssetsFromPackage()

        if (cansCenter().corePreferences.vfsEnabled) {
            CoreContextSDK.activateVFS()
        }

        val config = Factory.instance()
            .createConfigWithFactory(corePreferences.configPath, corePreferences.factoryConfigPath)
        corePreferences.config = config
        corePreferences.removeLegacyAccountPermissions()

        Factory.instance().setLoggerDomain(appName)
        Factory.instance().enableLogcatLogs(true)

        if (corePreferences.debugLogs || true) {
            Factory.instance().loggingService.setLogLevel(LogLevel.Message)
        }

        core = Factory.instance().createCoreWithConfig(config, context)

        val currentAcc = core.defaultAccount ?: core.accountList.firstOrNull()
        val chatUsername = currentAcc?.params?.identityAddress?.username ?: "default"
        val dbPath = context.filesDir.absolutePath + "/${chatUsername}-chats.db"

        core.config.apply {
            setString("storage", "backend", "sqlite")
            setString("storage", "uri", dbPath)
            setString("misc", "chat_database_path", dbPath)

            setBool("misc", "load_chat_rooms_from_db", true)
            setBool("misc", "chat_rooms_enabled", true)
            setBool("misc", "store_chat_logs", true)
            setBool("misc", "cpim_messages_enabled", true)

            setInt("lime", "enabled", 0)

            // Do not send a SIP unregister when core.stop() is called.
            // Keeping sip.unregister_on_stop = 0 preserves the existing registration,
            // including its pn-prid/FCM push parameters, so FreeSWITCH can continue
            // using push notifications after the app process stops.
            setInt("sip", "unregister_on_stop", 0)
        }

        core.removeListener(coreListenerStub)
        core.addListener(coreListenerStub)

        core.start()
        core.isVideoCaptureEnabled = true
        core.isVideoDisplayEnabled = true

        createNotificationChannels(context, notificationManager)

        core.ring = null
        core.isVibrationOnIncomingCallEnabled = true
        core.isNativeRingingEnabled = true
        core.config.setBool("audio", "android_disable_audio_focus_requests", true)
        if (Compatibility.hasTelecomManagerPermissions(context)) {
            TelecomHelper.singletonHolder().create(context)
            corePreferences.useTelecomManager = true
        }
        mVibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        Compatibility.setupAppStartupListener(context)
        registerCallMicrophoneRetry(context)
        coreContext = CoreContextSDK(context)
        coreContext.start()
        computeUserAgent()
    }

    private var callMicrophoneRetryRegistered = false

    // Adds microphone permissions to the call service upon activity resumption during active calls, handling cases where background answers (e.g., notification actions or headsets) cause initial rejections. No-ops once acquired.
    private fun registerCallMicrophoneRetry(context: Context) {
        if (callMicrophoneRetryRegistered) return
        val application = context.applicationContext as? Application ?: return
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                if (this@CansCenter::coreContext.isInitialized && core.callsNb > 0) {
                    coreContext.notificationsManager.startActiveCallForeground()
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        callMicrophoneRetryRegistered = true
    }

    private fun createNotificationChannels(
        context: Context,
        notificationManager: NotificationManagerCompat,
    ) {
        createServiceChannel(context, notificationManager)
        createMissedCallChannel(context, notificationManager)
        createIncomingCallChannel(context, notificationManager)
    }

    private fun createServiceChannel(
        context: Context,
        notificationManager: NotificationManagerCompat
    ) {
        // Create service notification channel
        val id = context.getString(R.string.notification_channel_service_id)
        val name = "$appName ${context.getString(R.string.notification_channel_service_name)}"
        val description =
            "$appName ${context.getString(R.string.notification_channel_service_name)}"
        val channel = NotificationChannel(id, name, NotificationManager.IMPORTANCE_LOW)
        channel.description = description
        channel.enableVibration(false)
        channel.enableLights(false)
        channel.setShowBadge(false)
        notificationManager.createNotificationChannel(channel)
    }

    private fun createMissedCallChannel(
        context: Context,
        notificationManager: NotificationManagerCompat,
    ) {
        val id = "$appName ${context.getString(R.string.notification_channel_missed_call_id)}"
        val name = "$appName ${context.getString(R.string.notification_channel_missed_call_name)}"
        val description =
            "$appName ${context.getString(R.string.notification_channel_missed_call_name)}"
        val channel = NotificationChannel(id, name, NotificationManager.IMPORTANCE_LOW)
        channel.description = description
        channel.lightColor = context.getColor(R.color.notification_led_color)
        channel.enableVibration(true)
        channel.enableLights(true)
        channel.setShowBadge(true)
        notificationManager.createNotificationChannel(channel)
    }

    private fun createIncomingCallChannel(
        context: Context,
        notificationManager: NotificationManagerCompat,
    ) {
        val id = "$appName ${context.getString(R.string.notification_channel_incoming_call_id)}"
        val name = "$appName ${context.getString(R.string.notification_channel_incoming_call_name)}"
        val description =
            "$appName ${context.getString(R.string.notification_channel_incoming_call_name)}"
        val channel = NotificationChannel(id, name, NotificationManager.IMPORTANCE_HIGH)
        channel.description = description
        channel.lightColor = context.getColor(R.color.notification_led_color)
        channel.enableVibration(true)
        channel.enableLights(true)
        channel.setShowBadge(true)
        notificationManager.createNotificationChannel(channel)
    }

    private fun getAccountCreator(): AccountCreator {
        core.loadConfigFromXml(corePreferences.linphoneDefaultValuesPath)
        accountCreator = core.createAccountCreator(corePreferences.xmlRpcServerUrl)
        accountCreator.language = Locale.getDefault().language

        accountCreator.reset()
        accountCreator.language = Locale.getDefault().language

        core.loadConfigFromXml(corePreferences.defaultValuesPath)
        return accountCreator
    }

    override fun register(
        username: String,
        password: String,
        domain: String,
        port: String,
        transport: CansTransport
    ) {
        if (username.isEmpty() || password.isEmpty() || domain.isEmpty() || port.isEmpty()) {
            registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
            return
        }

        val serverAddress = "${domain}:${port}"
        val transportType = if (transport.name.lowercase() == "tcp") {
            TransportType.Tcp
        } else {
            TransportType.Udp
        }

        accountCreator = getAccountCreator()
        accountCreator.username = username
        accountCreator.password = password
        accountCreator.domain = serverAddress
        accountCreator.displayName = ""
        accountCreator.transport = transportType

        val proxyConfig: ProxyConfig? = accountCreator.createProxyConfig()
        proxyConfigToCheck = proxyConfig

        if (proxyConfig == null) {
            registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
            return
        }

        val realm = domain.substringBefore(':')
        proxyConfig.conferenceFactoryUri = "sip:conference-factory@$realm"

        corePreferences.keepServiceAlive = false
        coreContext.notificationsManager.startForeground()
    }

    override fun removeInvalidProxyConfig() {
        val cfg = proxyConfigToCheck
        cfg ?: return
        val authInfo = cfg.findAuthInfo()
        if (authInfo != null) core.removeAuthInfo(authInfo)
        core.removeProxyConfig(cfg)
        proxyConfigToCheck = null
    }

    private fun computeUserAgent() {
        val deviceName: String = corePreferences.deviceName
        val appNameS = "${appName}: Android"
        val userAgent = "$appNameS/ ($deviceName) LinphoneSDK"
        val sdkVersion = context.getString(org.linphone.core.R.string.linphone_sdk_version)
        val sdkBranch = context.getString(org.linphone.core.R.string.linphone_sdk_branch)
        val sdkUserAgent = "$sdkVersion ($sdkBranch)"
        core.setUserAgent(userAgent, sdkUserAgent)
    }

    /** [finishAccountRemoval] posted out of a Core callback: the Core isn't changed from inside one. */
    private fun postFinishAccountRemoval(account: Account) {
        sdkScope.launch(Dispatchers.Main) { finishAccountRemoval(account) }
    }

    /** Final account removal after unregister; auth info removed last so unregister can pass 401. Idempotent. Main thread, never inside a Core callback. */
    private fun finishAccountRemoval(account: Account) {
        accountsPendingRemoval.remove(account)
        accountsRetriedForRemoval.remove(account)
        try {
            if (!core.accountList.contains(account)) return

            // The same identity signed in again while this one was being removed: its auth info
            // (matched by username/domain) and proxy config (matched by identity) would be the
            // new account's. Remove only this account then.
            val identity = account.params.identityAddress?.asStringUriOnly()
            val identityInUse = identity != null && core.accountList.any {
                it != account && it.params.identityAddress?.asStringUriOnly() == identity
            }

            val authInfo = if (identityInUse) null else account.findAuthInfo()
            val associatedProxy = if (identityInUse) null else core.proxyConfigList.find {
                it.identityAddress?.asStringUriOnly() == identity
            }

            if (identityInUse) {
                Log.w("[Account Removal]", "$identity is signed in again, keeping its auth info and proxy config")
            } else if (authInfo != null) {
                core.removeAuthInfo(authInfo)
            } else {
                Log.w("[Account Removal]", "Couldn't find matching auth info...")
            }

            core.removeAccount(account)

            if (associatedProxy != null && core.proxyConfigList.contains(associatedProxy)) {
                core.removeProxyConfig(associatedProxy)
            }

            if (core.defaultAccount == null && core.accountList.isNotEmpty()) {
                core.defaultAccount = core.accountList[0]
            }

            Log.i("[Account Removal]", "Removed account: ${account.params.identityAddress?.asString()}")
            core.refreshRegisters()
        } catch (e: Exception) {
            Log.e("[Account Removal]", "Error removing account: ${e.message}")
        } finally {
            // Once per removal, however it ended (Cleared, Failed, timeout, not registered).
            if (account == accountToDelete) {
                accountToDelete = null
                registerAccountListeners.forEach { it.onRegistration(RegisterState.CLEARED) }
            }
        }
    }

    /**
     * Removes every pending removal now, before the Core stops ([CoreContextSDK.stop],
     * [configureChatSettings]). Otherwise the account stays saved in the config with register off
     * and comes back after the restart, and the Account objects held here no longer match.
     */
    internal fun finishPendingAccountRemovals(reason: String) {
        if (accountsPendingRemoval.isEmpty()) return
        Log.w("[Account Removal]", "$reason: removing ${accountsPendingRemoval.size} pending account(s) now")
        accountsPendingRemoval.toList().forEach { finishAccountRemoval(it) }
    }

    /** Unregisters, then removes the account ([finishAccountRemoval]) on Cleared/Failed or timeout; unregistered ones go at once. */
    override fun removeAccount(index: Int) {
        if (index < 0 || index >= core.accountList.size) return

        val account = core.accountList[index]
        accountToDelete = account

        clearAccountTokens(account)

        val state = account.state
        val isRegistering = state == RegistrationState.Progress || state == RegistrationState.Refreshing
        if (!account.params.isRegisterEnabled || (state != RegistrationState.Ok && !isRegistering)) {
            Log.i("[Account Removal]", "Not registered ($state), removing at once")
            finishAccountRemoval(account)
            return
        }

        if (!accountsPendingRemoval.add(account)) return

        if (isRegistering) {
            // Disabling register while a REGISTER is in flight doesn't stop it, and no unregister
            // follows: the account ends up Ok and the server keeps it (seen on SIT). Wait for that
            // REGISTER to end; coreListenerStub unregisters on Ok, or removes on Failed.
            Log.i("[Account Removal]", "${account.params.identityAddress?.asString()} is $state, unregistering once it ends")
        } else {
            unregisterForRemoval(account)
        }

        sdkScope.launch {
            try {
                delay(ACCOUNT_UNREGISTER_TIMEOUT_MS)
                if (!accountsPendingRemoval.contains(account)) return@launch
                if (account.params.isRegisterEnabled) {
                    // Send the missing unregister now; keep auth info until it can answer the server's challenge.
                    Log.w("[Account Removal]", "Still registering after ${ACCOUNT_UNREGISTER_TIMEOUT_MS} ms, unregistering before removal")
                    unregisterForRemoval(account)
                    delay(ACCOUNT_UNREGISTER_GRACE_MS)
                    if (!accountsPendingRemoval.contains(account)) return@launch
                }
                Log.w("[Account Removal]", "No unregister result, removing anyway")
                finishAccountRemoval(account)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // The Core may be stopped or destroyed by now; never let this reach the host.
                Log.e("[Account Removal]", "Timeout removal failed: ${e.message}")
            }
        }
    }

    /** Disables register on an account [removeAccount] is removing, which sends the unregister. */
    private fun unregisterForRemoval(account: Account) {
        if (!account.params.isRegisterEnabled) return
        Log.i("[Account Removal]", "Unregistering ${account.params.identityAddress?.asString()} before removal")
        val params = account.params.clone()
        params.isRegisterEnabled = false
        account.params = params
    }

    override fun removeAccountAll() {
        val accounts = core.accountList.toList()
        accounts.forEach { acc ->
            try {
                clearAccountTokens(acc)

                acc.findAuthInfo()?.let { core.removeAuthInfo(it) }

                val params = acc.params.clone()
                params.isRegisterEnabled = false
                acc.params = params

                core.removeAccount(acc)
            } catch (e: Exception) {
                Log.e(TAG, "Error removing account", e)
            }
        }

        val proxies = core.proxyConfigList.toList()
        proxies.forEach { proxy ->
            try {
                proxy.findAuthInfo()?.let { core.removeAuthInfo(it) }

                core.removeProxyConfig(proxy)
            } catch (e: Exception) {
                Log.e(TAG, "Error removing proxy", e)
            }
        }

        val auths = core.authInfoList.toList()
        auths.forEach { auth ->
            try {
                core.removeAuthInfo(auth)
            } catch (e: Exception) {
                Log.e(TAG, "Error removing auth", e)
            }
        }

        core.defaultAccount = null
        accountToDelete = null
        accountsPendingRemoval.clear()
        accountsRetriedForRemoval.clear()
        proxyConfigToCheck = null

        core.refreshRegisters()
    }

    override fun startCall(addressToCall: String) {
        val remoteAddress: Address? = core.interpretUrl(addressToCall)
        remoteAddress
            ?: return // If address parsing fails, we can't continue with outgoing call process

        // We also need a CallParams object
        // Create call params expects a Call object for incoming calls, but for outgoing we must use null safely
        val params = core.createCallParams(null)
        params ?: return // Same for params

        // We can now configure it
        // Here we ask for no encryption but we could ask for ZRTP/SRTP/DTLS
        params.isVideoEnabled = false
        params.mediaEncryption = MediaEncryption.None
        // If we wanted to start the call with video directly
        //params.enableVideo(true)

        for (payload in core.audioPayloadTypes) {
            when (payload.mimeType.uppercase()) {
                "PCMU" -> {
                    payload.enable(true)
                }

                "PCMA" -> {
                    payload.enable(true)
                }
            }
        }

        // Finally we start the call
        core.inviteAddressWithParams(remoteAddress, params)
        // Call process can be followed in onCallStateChanged callback from core listener
    }

    override fun terminateCall() {
        if (core.callsNb == 0) return

        // If the call state isn't paused, we can get it using core.currentCall
        val call = core.currentCall ?: core.calls[0]
        call ?: return

        // Terminating a call is quite simple
        call.terminate()
    }

    override fun terminateAllCalls() {
        if (core.callsNb == 0) return
        core.terminateAllCalls()
    }

    override fun pause(index: Int, addressToCall: String) {
        val call = cansCenter().core.calls[index]
        if (call.remoteAddress.username == addressToCall) {
            call.pause()
        }
    }

    override fun resume(index: Int, addressToCall: String) {
        val call = cansCenter().core.calls[index]
        if (call.remoteAddress.username == addressToCall) {
            call.resume()
        }
    }

    override fun terminate(index: Int, addressToCall: String) {
        val call = cansCenter().core.calls[index]
        if (call.remoteAddress.username == addressToCall) {
            call.terminate()
        }
    }

    override fun startAnswerCall() {
        val remoteSipAddress = destinationRemoteAddress
        val remoteAddress = core.interpretUrl(remoteSipAddress)
        val call =
            if (remoteAddress != null) core.getCallByRemoteAddress2(remoteAddress) else null
        if (call == null) {
            Log.e("[CansSDK]", "Couldn't find call from remote address $remoteSipAddress")
            return
        }
        answerCall(call)
    }

    override fun accountList(): ArrayList<String> {
        val accounts = cansCenter().core.accountList
        return ArrayList(
            accounts.map { it.params.identityAddress?.username.orEmpty() }
        )
    }

    override fun defaultAccount(index: Int, phoneNumber: String) {
        val account = cansCenter().core.accountList[index]
        if (account.params.identityAddress?.username == phoneNumber) {
            cansCenter().core.defaultAccount = account
        }
    }

    private fun answerCall(call: Call) {
        Log.i("[CansSDK]", "Answering call $call")
        val params = core.createCallParams(call)

        params?.isVideoEnabled = false

        if (CansUtils.checkIfNetworkHasLowBandwidth(context)) {
            Log.w("[CansSDK]", "Enabling low bandwidth mode!")
            params?.isLowBandwidthEnabled = true
        }
        call.acceptWithParams(params)
    }

    override fun isPauseState(): Boolean {
        return core.currentCall?.state == Call.State.Paused || core.currentCall?.state == Call.State.Pausing || core.currentCall?.state == Call.State.PausedByRemote
    }

    override fun isOutgoingState(): Boolean {
        return core.currentCall?.state == Call.State.OutgoingRinging || core.currentCall?.state == Call.State.OutgoingProgress || core.currentCall?.state == Call.State.OutgoingInit || core.currentCall?.state == Call.State.OutgoingEarlyMedia
    }

    override fun toggleSpeaker() {
        if (AudioRouteUtils.isSpeakerAudioRouteCurrentlyUsed()) {
            forceEarpieceAudioRoute()
        } else {
            routeAudioToSpeaker()
            currentAudioRoute = AudioRoute.SPEAKER
        }
    }

    override fun refreshRegister() {
        core.refreshRegisters()
    }

    override fun resumeRegistration() {
        val proxyConfig = core.defaultProxyConfig
        if (proxyConfig != null && !proxyConfig.isRegisterEnabled) {
            proxyConfig.edit()
            proxyConfig.isRegisterEnabled = true
            proxyConfig.done()
        }
        core.refreshRegisters()
    }

    override fun registerAccount(username: String, password: String, domain: String) {
        if (username.isEmpty() || password.isEmpty() || domain.isEmpty()) {
            registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
            return
        }

        accountCreator = getAccountCreator()
        val result = accountCreator.setUsername(username)
        if (result != AccountCreator.UsernameStatus.Ok) {
            Log.e(
                "[Assistant]",
                " [Account Login] Error [${result.name}] setting the username: $username"
            )
            registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
            return
        }
        Log.i("[Assistant]", "[Account Login] Username is ${accountCreator.username}")

        val result2 = accountCreator.setPassword(password)
        if (result2 != AccountCreator.PasswordStatus.Ok) {
            Log.e("[Assistant]", " [Account Login] Error [${result2.name}] setting the password")
            registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
            return
        }

        val result3 = accountCreator.setDomain(domain)
        if (result3 != AccountCreator.DomainStatus.Ok) {
            Log.e("[Assistant]", " [Account Login] Error [${result3.name}] setting the domain")
            registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
            return
        }

        val okHttpClient: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor(ProvisioningInterceptor())
            .addNetworkInterceptor(
                ProvisioningInterceptor(),
            )
            .build()

        val retrofit: Retrofit = Retrofit.Builder()
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .baseUrl("https://voxxycloud.com/Cpanel/")
            .build()

        val provisioningService: ProvisioningService =
            retrofit.create(ProvisioningService::class.java)

        val requestBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("idToken", "")
            .addFormDataPart("action", "provision")
            .addFormDataPart("username", username)
            .addFormDataPart("password", password)
            .build()

        val url = "https://$domain/Cpanel/provision/mobile/"

        val callProvisioningData: retrofit2.Call<ProvisioningData?>? =
            provisioningService.getProvisioningData(url, requestBody)

        callProvisioningData?.let { callProvisioning ->
            callProvisioning.enqueue(
                object : retrofit2.Callback<ProvisioningData?> {
                    override fun onResponse(
                        call: retrofit2.Call<ProvisioningData?>,
                        response: retrofit2.Response<ProvisioningData?>,
                    ) {
                        Log.i("Response success", response.message())
                        if (response.isSuccessful) {
                            response.body().let { body ->
                                val provisioningData: ProvisioningData? = body
                                provisioningData?.let { provisioning ->
                                    val results: List<ProvisioningResult> = provisioning.results
                                    if (results.isNotEmpty()) {
                                        val result = results[0]
                                        accountCreator.username = result.extension?.trim()
                                        accountCreator.password = result.secret?.trim()
                                        accountCreator.domain = result.domain?.trim()
                                        if (result.transport?.lowercase() == "tcp") {
                                            accountCreator.transport = TransportType.Tcp
                                        } else {
                                            accountCreator.transport = TransportType.Udp
                                        }

                                        Log.i(
                                            "[registerAccount]",
                                            "[Account Login] Username is 3333"
                                        )

                                        if (!createProxyConfig()) {
                                            Log.i(
                                                "createProxyConfig",
                                                "Error: Failed to create account object"
                                            )
                                            registerListeners.forEach {
                                                it.onRegistration(
                                                    RegisterState.FAIL
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
                            return
                        }
                    }

                    override fun onFailure(
                        call: retrofit2.Call<ProvisioningData?>,
                        t: Throwable,
                    ) {
                        registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
                        Log.e("Response fail", "${t.message}")
                    }
                },
            )
        }
    }

    private fun createProxyConfig(): Boolean {
        val proxyConfig: ProxyConfig? = accountCreator.createProxyConfig()
        proxyConfigToCheck = proxyConfig

        if (proxyConfig == null) {
            Log.e("[Assistant]", "[Account Login] Account creator couldn't create proxy config")
            //  onErrorEvent.value = Event("Error: Failed to create account object")
            return false
        }

        proxyConfig.isPushNotificationAllowed = true

        val realm = accountCreator.domain?.substringBefore(':')
        if (!realm.isNullOrEmpty()) {
            proxyConfig.conferenceFactoryUri = "sip:conference-factory@$realm"
        }

        Log.i("[Assistant]", " [Account Login] Proxy config created")
        return true
    }

    override fun toggleMuteMicrophone() {
        if (!PermissionHelper.singletonHolder().get().hasRecordAudioPermission()) {
            return
        }

        val micEnabled = core.isMicEnabled
        core.isMicEnabled = !micEnabled
    }

    override fun updateAudioRelated() {
        AudioRouteUtils.isSpeakerAudioRouteCurrentlyUsed()
        AudioRouteUtils.isBluetoothAudioRouteCurrentlyUsed()
        updateAudioRoutesState()
    }

    override fun updateAudioRoutesState() {
        val bluetoothAdapter: BluetoothAdapter = BluetoothAdapter.getDefaultAdapter()
        audioRoutesEnabled = bluetoothAdapter.isEnabled
    }

    override fun forceEarpieceAudioRoute() {
        currentAudioRoute = AudioRoute.EARPIECE_OR_HEADSET
        if (AudioRouteUtils.isHeadsetAudioRouteAvailable()) {
            AudioRouteUtils.routeAudioToHeadset()
        } else {
            AudioRouteUtils.routeAudioToEarpiece()
        }
    }

    override fun routeAudioToHeadset() {
        currentAudioRoute = AudioRoute.EARPIECE_OR_HEADSET
        AudioRouteUtils.routeAudioToHeadset()
    }

    override fun routeAudioToBluetooth() {
        currentAudioRoute = AudioRoute.BLUETOOTH
        AudioRouteUtils.routeAudioToBluetooth()
        audioManager?.startBluetoothSco()
        audioManager?.isBluetoothScoOn = true
    }

    override fun routeAudioToSpeaker() {
        AudioRouteUtils.routeAudioToSpeaker()
    }

    override fun audioDevicesListUpdated() {
        if (!isBluetoothState && corePreferences.routeAudioToBluetoothIfAvailable) {
            val bluetoothAdapter: BluetoothAdapter = BluetoothAdapter.getDefaultAdapter()
            if (bluetoothAdapter.isEnabled) {
                if (ActivityCompat.checkSelfPermission(
                        coreContext.context,
                        Manifest.permission.BLUETOOTH_CONNECT,
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    val connectedDevices =
                        bluetoothAdapter.getProfileConnectionState(BluetoothProfile.HEADSET)
                    if (connectedDevices == BluetoothProfile.STATE_CONNECTED) {
                        println("[bluetoothAdapter] Audio devices list updated ${bluetoothAdapter.name}")
                        audioManager?.startBluetoothSco()
                        audioManager?.isBluetoothScoOn = true
                        AudioRouteUtils.routeAudioToBluetooth()
                    } else {
                        if (AudioRouteUtils.isHeadsetAudioRouteAvailable()) {
                            AudioRouteUtils.routeAudioToHeadset()
                        }
                        println("[bluetoothAdapter] Audio devices list updated no connect")
                    }
                }
            }
        } else if (AudioRouteUtils.isHeadsetAudioRouteAvailable()) {
            AudioRouteUtils.routeAudioToHeadset()
        }
        updateAudioRoutesState()
    }

    private fun vibrator() {
        if (mVibrator.hasVibrator()) {
            DeviceUtils.vibrate(mVibrator)
        }
    }

    override fun isCallLogMissed(): Boolean {
        return (
                callCans.callLog.dir == Call.Dir.Incoming &&
                        (
                                callCans.callLog.status == Call.Status.Missed ||
                                        callCans.callLog.status == Call.Status.Aborted ||
                                        callCans.callLog.status == Call.Status.EarlyAborted ||
                                        callCans.callLog.status == Call.Status.Declined
                                )
                )
    }

    fun isCallLogMissed(callLog: CallLog): Boolean {
        return (
                callLog.dir == Call.Dir.Incoming &&
                        (
                                callLog.status == Call.Status.Missed ||
                                        callLog.status == Call.Status.Aborted ||
                                        callLog.status == Call.Status.EarlyAborted ||
                                        callLog.status == Call.Status.Declined
                                )
                )
    }

    override fun requestPermissionPhone(activity: Activity) {
        if (!PermissionHelper.singletonHolder().get().hasReadPhoneStatePermission()) {
            Log.i("[$TAG]", "Asking for READ_PHONE_STATE permission")
            activity.requestPermissions(
                arrayOf(
                    Manifest.permission.READ_PHONE_STATE,
                    Manifest.permission.RECORD_AUDIO
                ), 0
            )
        } else if (!PermissionHelper.singletonHolder().get().hasPostNotificationsPermission()) {
            // Don't check the following the previous permission is being asked
            Log.i("[$TAG]", "Asking for POST_NOTIFICATIONS permission")
            Compatibility.requestPostNotificationsPermission(activity, 2)
        }

        // See https://developer.android.com/about/versions/14/behavior-changes-14#fgs-types
        if (Build.VERSION.SDK_INT >= (Build.VERSION_CODES.UPSIDE_DOWN_CAKE)) {
            val fullScreenIntentPermission = Compatibility.hasFullScreenIntentPermission(
                activity
            )
            if (!fullScreenIntentPermission) {
                Compatibility.requestFullScreenIntentPermission(activity)
            }
        }
    }

    override fun requestPermissionAudio(activity: Activity) {
        val permissionsRequiredList = arrayListOf<String>()

        if (!PermissionHelper.singletonHolder().get().hasRecordAudioPermission()) {
            Log.i("[$TAG]", "Asking for RECORD_AUDIO permission")
            permissionsRequiredList.add(Manifest.permission.RECORD_AUDIO)
        }

        if (Build.VERSION.SDK_INT >= (Build.VERSION_CODES.S) && !PermissionHelper.singletonHolder()
                .get().hasBluetoothConnectPermission()
        ) {
            Log.i("[$TAG]", "Asking for BLUETOOTH_CONNECT permission")
            permissionsRequiredList.add(Compatibility.BLUETOOTH_CONNECT)
        }

        if (permissionsRequiredList.isNotEmpty()) {
            val permissionsRequired = arrayOfNulls<String>(permissionsRequiredList.size)
            permissionsRequiredList.toArray(permissionsRequired)
            activity.requestPermissions(permissionsRequired, 3)
        }
    }

    override fun enableTelecomManager(activity: Activity) {
        Log.i("[$TAG]", " Telecom Manager permissions granted")
        if (!TelecomHelper.singletonHolder().exists()) {
            Log.i("[$TAG]", " Creating Telecom Helper")
            if (Compatibility.hasTelecomManagerFeature(activity)) {
                TelecomHelper.singletonHolder().create(activity)
            } else {
                Log.e(
                    "[$TAG]",
                    " Telecom Helper can't be created, device doesn't support connection service!"
                )
            }
        } else {
            Log.e("[$TAG]", " Telecom Manager was already created ?!")
        }
        cansCenter().corePreferences.useTelecomManager = true
    }

    override fun checkTelecomManagerPermissions(activity: Activity) {
        if (!cansCenter().corePreferences.useTelecomManager) {
            Log.i("[$TAG]", "Telecom Manager feature is disabled")
            if (cansCenter().corePreferences.manuallyDisabledTelecomManager) {
                Log.w("[$TAG]", " User has manually disabled Telecom Manager feature")
            } else {
                if (Compatibility.hasTelecomManagerPermissions(activity)) {
                    enableTelecomManager(activity)
                } else {
                    Log.i("[$TAG]", " Asking for Telecom Manager permissions")
                    Compatibility.requestTelecomManagerPermissions(activity, 1)
                }
            }
        } else {
            Log.i("[$TAG]", " Telecom Manager feature is already enabled")
        }
    }

    override fun callLogsAll(): ArrayList<GroupedCallLogData> {
        val list = arrayListOf<GroupedCallLogData>()
        var previousCallLogGroup: GroupedCallLogData? = null

        for (callLog in core.callLogs) {
            val historyModel = HistoryModel(
                phoneNumber = callLog.remoteAddress.username ?: "",
                name = callLog.remoteAddress.displayName ?: "",
                state = onCallState(callLog),
                time = TimestampUtils.convertMillisToTime(callLog.startDate),
                date = TimestampUtils.formatDate(context, callLog.startDate),
                startDate = callLog.startDate,
                duration = duration(callLog),
                callID = callLog.callId.toString(),
                localAddress = callLog.localAddress,
                remoteAddress = callLog.remoteAddress
            )

            if (previousCallLogGroup == null) {
                previousCallLogGroup = GroupedCallLogData(historyModel)
            } else if (previousCallLogGroup.lastCallLog.localAddress.weakEqual(callLog.localAddress) &&
                previousCallLogGroup.lastCallLog.remoteAddress.weakEqual(callLog.remoteAddress)
            ) {
                val previousStatus = previousCallLogGroup.lastCallLog.state
                if (previousStatus == onCallState(callLog)) {
                    if (TimestampUtils.isSameDay(
                            previousCallLogGroup.lastCallLog.startDate,
                            callLog.startDate,
                        )
                    ) {
                        previousCallLogGroup.callLogs.add(historyModel)
                        previousCallLogGroup.lastCallLog = historyModel
                    } else {
                        list.add(previousCallLogGroup)
                        previousCallLogGroup = GroupedCallLogData(historyModel)
                    }
                } else {
                    list.add(previousCallLogGroup)
                    previousCallLogGroup = GroupedCallLogData(historyModel)
                }
            } else {
                list.add(previousCallLogGroup)
                previousCallLogGroup = GroupedCallLogData(historyModel)
            }
        }

        if (previousCallLogGroup != null && !list.contains(previousCallLogGroup)) {
            list.add(previousCallLogGroup)
        }

        return list
    }


    override fun updateMissedCallLogs() {
        val missedList: ArrayList<GroupedCallLogData> = arrayListOf()
        var previousMissedCallLogGroup: GroupedCallLogData? = null
        missedCallLogs.clear()

        for (callLog in core.callLogs) {
            val historyModel = HistoryModel(
                phoneNumber = callLog.remoteAddress.username ?: "",
                name = callLog.remoteAddress.displayName ?: "",
                state = onCallState(callLog),
                time = TimestampUtils.convertMillisToTime(callLog.startDate),
                date = TimestampUtils.formatDate(context, callLog.startDate),
                startDate = callLog.startDate,
                duration = duration(callLog),
                callID = callLog.callId.toString(),
                localAddress = callLog.localAddress,
                remoteAddress = callLog.remoteAddress
            )

            if (historyModel.state == CallState.MissCall) {
                if (previousMissedCallLogGroup == null) {
                    previousMissedCallLogGroup = GroupedCallLogData(historyModel)
                } else if (previousMissedCallLogGroup.lastCallLog.localAddress.weakEqual(callLog.localAddress) &&
                    previousMissedCallLogGroup.lastCallLog.remoteAddress.weakEqual(callLog.remoteAddress)
                ) {
                    if (TimestampUtils.isSameDay(
                            previousMissedCallLogGroup.lastCallLog.startDate,
                            callLog.startDate
                        )
                    ) {
                        previousMissedCallLogGroup.callLogs.add(historyModel)
                        previousMissedCallLogGroup.lastCallLog = historyModel
                    } else {
                        missedList.add(previousMissedCallLogGroup)
                        previousMissedCallLogGroup = GroupedCallLogData(historyModel)
                    }
                } else {
                    missedList.add(previousMissedCallLogGroup)
                    previousMissedCallLogGroup = GroupedCallLogData(historyModel)
                }
            }
        }

        if (previousMissedCallLogGroup != null && !missedList.contains(previousMissedCallLogGroup)) {
            missedList.add(previousMissedCallLogGroup)
        }

        missedCallLogs.addAll(missedList)

        val callLogs: ArrayList<HistoryModel> = arrayListOf()
        missedCallLogs.forEach {
            it.lastCallLog.listCall = it.callLogs.size
            callLogs.add(it.lastCallLog)
        }
    }

    private fun duration(it: CallLog): String {
        return if (isCallLogMissed(it)) {
            ""
        } else {
            TimestampUtils.durationCallingTime(it.duration)
        }
    }

    private fun onCallState(callLog: CallLog): CallState {
        return if (callLog.dir == Call.Dir.Incoming) {
            if (isCallLogMissed(callLog)) {
                CallState.MissCall
            } else {
                CallState.IncomingCall
            }
        } else {
            CallState.CallOutgoing
        }
    }

    override fun transferNow(phoneNumber: String): Boolean {
        val currentCall = core.currentCall ?: core.calls.firstOrNull()
        if (currentCall == null) {
            Log.e("[Context]", "Couldn't find a call to transfer")
            return false
        } else {
            val address = core.interpretUrl(phoneNumber)
            if (address != null) {
                Log.i("[Context]", "Transferring current call to $phoneNumber")
                currentCall.transferTo(address)
                return true
            } else {
                return false
            }
        }
    }

    override fun askFirst(phoneNumber: String): Boolean {
        if (core.callsNb == 2) {
            val calls = core.calls
            val firstCall = calls.first()
            val secondCall = calls[1]
            firstCall.transferToAnother(secondCall)
            return true
        } else {
            return false
        }
    }

    override fun dtmfKey(key: String) {
        val keyDtmf = key.single()
        core.playDtmf(keyDtmf, 1)
        core.currentCall?.sendDtmf(keyDtmf)

        if (mVibrator.hasVibrator() && corePreferences.dtmfKeypadVibration) {
            Compatibility.eventVibration(mVibrator)
        }
    }

    override fun mergeCallsIntoConference() {
        sdkScope.launch {
            try {
                val callsCount = core.callsNb
                val defaultAccount = CansUtils.getDefaultAccount()
                val subject =
                    if (defaultAccount != null && defaultAccount.params.audioVideoConferenceFactoryAddress != null) {
                        Log.i(TAG, "Merging [$callsCount] calls into a remotely hosted conference")
                        coreContext.context.getString(R.string.conference_remotely_hosted_title)
                    } else {
                        Log.i(TAG, "Merging [$callsCount] calls into a locally hosted conference")
                        coreContext.context.getString(R.string.conference_locally_hosted_title)
                    }

                Log.i(TAG, "Merging [$callsCount] createGroupCall")
                val conference = CansUtils.createGroupCall(defaultAccount, subject)
                if (conference == null) {
                    Log.e(TAG, "Failed to create conference!")
                } else {
                    Log.i(TAG, "Merging [$callsCount] [${core.calls}] conference")
                    conference.addParticipants(core.calls)
                }
            } catch (e: Exception) {
                Log.i(TAG, "Merging: $e")
            }
        }
    }

    override fun splitConference() {
        sdkScope.launch {
            try {
                if (!::conferenceCore.isInitialized) {
                    return@launch
                }
                val conference = conferenceCore

                val participants = conference.participantList.toList()
                participants.forEach { participant ->
                    try {
                        conference.removeParticipant(participant)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error removing participant: ${e.message}")
                    }
                }

                Thread.sleep(200)

                conference.terminate()
                isInConference = false
            } catch (e: Exception) {
                Log.e(TAG, "Error splitting conference: ${e.message}", e)
            }
        }
    }

    override fun signOutOKTADomain(
        activity: Activity,
        callback: (Boolean) -> Unit
    ) {
        OKTARepository.signOutOKTA(
            activity = activity
        ) { resultCallback ->
            if (resultCallback) {
                Log.d("SDK", "signOutOKTADomain -> removeAccountAll")
                removeAccountAll()
            }
            callback(resultCallback)
        }
    }

    override fun signInOKTADomain(
        apiURL: String,
        domain: String,
        activity: Activity,
        onResult: (Int) -> Unit
    ) {
        var usernameOKTA: String
        var passwordOKTA: String
        var domainNameOKTA: String

        var isWaitingWebView = false

        OKTARepository.fetchOKTAClient(
            apiURL = apiURL,
            inputDomain = domain,
            context = context,
        ) { response ->
            response?.let { data ->
                cansCenter().corePreferences.discoveryURL =
                    data.discoveryUrl
                cansCenter().corePreferences.clientID = data.clientId

                // Save Domain
                val loginInfo = cansCenter().corePreferences.loginInfo
                val newLoginInfo = loginInfo.copy(
                    domainOKTACurrent = data.domainName,
                )
                cansCenter().corePreferences.loginInfo = newLoginInfo

                OktaWebAuth.setupWebAuth(
                    context,
                    data.discoveryUrl,
                    data.clientId
                )

                OktaWebAuth.setupWebAuthCallback(
                    activity,
                    webAuth,
                    object :
                        OktaWebAuth.Companion.TokenRefreshCallback {
                        override fun onTokenRefreshed(
                            isAuthenticated: Boolean
                        ) {
                            if (isAuthenticated) {
                                fetchSignInOKTA(
                                    apiURL,
                                ) { signInResponse ->
                                    if (signInResponse != null) {
                                        if (signInResponse.data != null) {
                                            decryptLogin(signInResponse.data) { decodedPassword, signInData ->
                                                if (decodedPassword != null && signInData != null) {
                                                    usernameOKTA = signInData.sip_username ?: ""
                                                    passwordOKTA = decodedPassword
                                                    domainNameOKTA = signInResponse.data.domain_name

                                                    Log.d("SDK", "onTokenRefreshed -> removeAccountAll")
                                                    removeAccountAll()

                                                    registerSIPBcrypt(
                                                        usernameOKTA,
                                                        passwordOKTA,
                                                        domainNameOKTA,
                                                        "8446",
                                                        CansTransport.TCP
                                                    )
                                                } else {
                                                    registerListeners.forEach {
                                                        it.onRegistration(
                                                            RegisterState.FAIL
                                                        )
                                                    }
                                                }
                                            }
                                            onResult(signInResponse.code)
                                            cansCenter().corePreferences.isSignInOKTANotConnected =
                                                false
                                        } else { // ELSE signInResponse.data != null
                                            when (signInResponse.code) {
                                                301 -> {
                                                    cansCenter().corePreferences.isSignInOKTANotConnected =
                                                        true
                                                }

                                                else -> {
                                                    cansCenter().corePreferences.isSignInOKTANotConnected =
                                                        false
                                                }
                                            }
                                            onResult(signInResponse.code)
                                            registerListeners.forEach {
                                                it.onRegistration(
                                                    RegisterState.FAIL
                                                )
                                            }
                                        }
                                    } else { // ELSE signInResponse != null
                                        onResult(-1)
                                        registerListeners.forEach {
                                            it.onRegistration(
                                                RegisterState.FAIL
                                            )
                                        }
                                    }
                                }
                            } else { // ELSE isAuthenticated
                                onResult(-1)
                                registerListeners.forEach {
                                    it.onRegistration(
                                        RegisterState.FAIL
                                    )
                                }
                            }
                        }
                    })

                val payload =
                    AuthenticationPayload.Builder().build()
                webAuth.signIn(activity, payload)
                isWaitingWebView = true

            } ?: run {
                if (!isWaitingWebView) {
                    onResult(-1)
                    registerListeners.forEach {
                        it.onRegistration(
                            RegisterState.FAIL
                        )
                    }
                }
            }
        }
    }

    override fun fetchSignInOKTA(apiURL: String, callback: (SignInOKTAResponseData?) -> Unit) {
        OKTARepository.fetchSignInOKTA(
            context,
            apiURL,
            cansCenter().corePreferences.loginInfo.tokenOkta ?: "",
            cansCenter().corePreferences.loginInfo.domainOKTACurrent ?: ""
        ) { signInResponse ->
            if (signInResponse != null) {
                callback(signInResponse)
            } else {
                callback(null)
            }
        }
    }

    private fun decryptLogin(
        dataLogin: SignInOKTAResponseData.Data,
        callback: (String?, SignIn?) -> Unit
    ) {
        val jsonString = AESFactory.decrypt(dataLogin.user_credentials)

        if (jsonString != null) {
            val dataSignIn = Gson().fromJson(jsonString, SignIn::class.java)
            val loginInfo = cansCenter().corePreferences.loginInfo
            val newLoginInfo = loginInfo.copy(
                tokenSignIn = dataLogin.access_token,
                logInType = LogInType.OKTA.value,
                domainOKTACurrent = dataLogin.domain_name,
            )
            cansCenter().corePreferences.loginInfo = newLoginInfo

            if (dataSignIn.sip_password != null) {
                decodeBase64(dataSignIn.sip_password) { passwordDecode ->
                    callback(passwordDecode, dataSignIn)
                }
            } else {
                callback(null, null)
            }
        } else {
            callback(null, null)
        }
    }

    private fun decodeBase64(encodedString: String, callback: (String?) -> Unit) {
        try {
            val decodedBytes = Base64.decode(encodedString, Base64.DEFAULT)
            callback(String(decodedBytes, Charsets.UTF_8))
        } catch (e: IllegalArgumentException) {
            callback(null)
        }
    }

    override fun isSignInOKTANotConnected(): Boolean {
        return corePreferences.isSignInOKTANotConnected
    }

    override fun checkSessionOKTAExpire(activity: Activity, callback: (Boolean) -> Unit) {
        if (core.callsNb == 0) {
            if (corePreferences.loginInfo.logInType == LogInType.OKTA.value) {
                if (OktaWebAuth.isWebAuthInitialized()) {
                    // webAuth is ready to use
                    OktaWebAuth.checkSession(activity) { isSessionValid ->
                        if (isSessionValid) {
//                            removeAccount()
                            Log.d("SDK", "checkSessionOKTAExpire -> removeAccountAll")
                            removeAccountAll()
                        }
                        callback(isSessionValid)
                    }
                } else {
                    // webAuth is NOT initialized
                    callback(false)
                }
            } else {
                callback(false)
            }
        } else {
            callback(false)
        }
    }

    override fun addCansRegisterListener(listener: CansRegisterListenerStub) {
        registerListeners.add(listener)
    }

    override fun removeCansRegisterListener(listener: CansRegisterListenerStub) {
        registerListeners.remove(listener)
    }

    override fun addCansCallListener(listener: CansListenerStub) {
        listeners.add(listener)
    }

    override fun removeCansCallListener(listener: CansListenerStub) {
        listeners.remove(listener)
    }

    override fun addCansRegisterAccountListener(
        indexAccount: Int,
        listener: CansRegisterAccountListenerStub
    ) {
        val accounts = core.accountList
        if (indexAccount < 0 || indexAccount >= accounts.size) {
            return
        }
        val account = accounts[indexAccount]
        if (::accountDefault.isInitialized) {
            accountDefault.removeListener(accountListener)
        }
        accountDefault = account
        accountDefault.addListener(accountListener)
        registerAccountListeners.add(listener)
    }

    override fun removeCansRegisterAccountListener(
        listener: CansRegisterAccountListenerStub
    ) {
        if (::accountDefault.isInitialized) {
            accountDefault.removeListener(accountListener)
        }
        registerAccountListeners.remove(listener)
    }

    override fun removeAllListener() {
        listeners.clear()
        registerListeners.clear()
    }

    override fun registerSIPBcrypt(
        username: String,
        password: String,
        domain: String,
        port: String,
        transport: CansTransport
    ) {
        if (username.isEmpty() || password.isEmpty() || domain.isEmpty() || port.isEmpty()) {
            registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
            return
        }

        val transportType = when (transport) {
            CansTransport.TCP -> TransportType.Tcp
            CansTransport.TLS -> TransportType.Tls
            else -> TransportType.Udp
        }
        val transportParam = transport.name.lowercase()

        val realm = domain.substringBefore(':')
        val ha1Hex = SecureUtils.md5("$username:$realm:$password") // MD5(username:realm:password)

        val factory = Factory.instance()
        val auth = factory.createAuthInfo(
            /* username */ username,
            /* userid   */ null,
            /* passwd   */ null,
            /* ha1      */ ha1Hex,
            /* realm    */ realm,
            /* domain   */ realm,
            /* algo     */ null
        )
        core.addAuthInfo(auth)

        accountCreator = getAccountCreator()

        val resultUsername = accountCreator.setUsername(username)
        if (resultUsername != AccountCreator.UsernameStatus.Ok) {
            registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
            return
        }

        val resultDomain = accountCreator.setDomain(realm)
        if (resultDomain != AccountCreator.DomainStatus.Ok) {
            registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
            return
        }

        accountCreator.displayName = ""
        accountCreator.transport = transportType

        val proxyConfig: ProxyConfig? = accountCreator.createProxyConfig()
        proxyConfigToCheck = proxyConfig

        if (proxyConfig == null) {
            registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
            return
        }

        proxyConfig.edit()
        proxyConfig.serverAddr = "sip:$realm:$port;transport=$transportParam"
        proxyConfig.conferenceFactoryUri = "sip:conference-factory@$realm"
        proxyConfig.contactUriParameters = "app-login-type=sip"
        proxyConfig.done()

        corePreferences.loginInfo = corePreferences.loginInfo.copy(logInType = LogInType.SIP.value)

        corePreferences.keepServiceAlive = false
        coreContext.notificationsManager.startForeground()
    }

    override fun getDurationByAddress(address: String): Int {
        if (core.callsNb == 0) return 0

        val targetCall = core.calls.find { call ->
            call.remoteAddress.username == address
        }

        return targetCall?.duration ?: 0
    }

    override fun isConferenceInitialized(): Boolean = ::conferenceCore.isInitialized

    override fun forceSetPasswordBcrypt(
        domainId: String,
        userId: String,
        token: String,
        newPassword: String,
        callback: (Boolean, String?) -> Unit
    ) {
        sdkScope.launch {
            try {
                val cachedApiLoginUrl = corePreferences.apiLoginURL ?: ""

                if (cachedApiLoginUrl.isEmpty()) {
                    callback(false, "API URL is missing. Please login again.")
                    return@launch
                }

                val loginManager = LoginBcryptManager(cachedApiLoginUrl)

                withContext(Dispatchers.IO) {
                    loginManager.forceSetPassword(domainId, userId, token, newPassword)
                }


                callback(true, null)
            } catch (e: Exception) {
                callback(false, e.message)
            }
        }
    }

    override fun registerAccountV3Bcrypt(
        username: String,
        password: String,
        domain: String,
        apiURL: String
    ) {
        corePreferences.apiLoginURL = apiURL
        if (username.isEmpty() || password.isEmpty() || domain.isEmpty()) {
            registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
            return
        }

        sdkScope.launch {
            try {
                val pwdMD5 = SecureUtils.md5(password)
                val loginManager = LoginBcryptManager(apiURL)

                val v3Result = withContext(Dispatchers.IO) {
                    val usernameV3 = "$username@$domain"
                    loginManager.getLoginAccountV3(usernameV3, pwdMD5)
                }

                val v3Data = v3Result.response.data
                if (v3Data == null) {
                    registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
                    return@launch
                }

                if (v3Data.user.passwordResetRequired) {
                    val jsonPayload = Gson().toJson(
                        mapOf(
                            "action" to EVENT_PASSWORD_RESET,
                            "token" to v3Data.token,
                            "userId" to v3Data.user.id,
                            "domainId" to v3Data.user.domainId
                        )
                    )

                    registerListeners.forEach { it.onRegistration(RegisterState.NONE, jsonPayload) }
                    return@launch
                }

                val accessToken = v3Data.token
                val domainUuid = v3Data.user.domainId

                try {
                    val resp = loginManager.getLoginAccount(accessToken, domainUuid, true)
                    val targetErrorCodes = listOf(404, 424)

                    if (resp.code() in targetErrorCodes) {
                        val jsonPayload = Gson().toJson(
                            mapOf(
                                "action" to EVENT_SIP_NOT_LINKED,
                                "message" to "SIP Account not linked"
                            )
                        )
                        registerListeners.forEach {
                            it.onRegistration(RegisterState.NONE, jsonPayload)
                        }
                        return@launch
                    }

                    if (!resp.isSuccessful) {
                        registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
                        return@launch
                    }

                    val credentials = resp.body()?.data

                    if (credentials == null) {
                        registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
                        return@launch
                    }

                    val extension = credentials.extension ?: ""
                    val currentSipAddress = "$extension@$domain"

                    corePreferences.setAccessToken(currentSipAddress, accessToken)
                    corePreferences.setDomainUUID(currentSipAddress, domainUuid)

                    val identity = credentials.sipAccountIdentity(username, domain)
                    val realm = identity.domain
                    // Keyed by the identity the account is created with below, not by
                    // `currentSipAddress`: the two differ when `sip-credentials` returns another
                    // domain or no extension, and lookup and sign-out only know the identity.
                    // Always overwritten: a response without `user` clears the old one.
                    corePreferences.setSignInUser(identity.address, v3Result.rawUser)

                    val loginPort = 8446
                    val loginTransport = TransportType.Tcp

                    val factory = Factory.instance()
                    val auth = factory.createAuthInfo(
                        /* username */ identity.username,
                        /* userid   */ null,
                        /* passwd   */ null,
                        /* ha1      */ credentials.sipCreds,
                        /* realm    */ realm,
                        /* domain   */ realm,
                        /* algo     */ null
                    )
                    core.addAuthInfo(auth)

                    accountCreator = getAccountCreator()

                    val resultUsername = accountCreator.setUsername(identity.username)
                    if (resultUsername != AccountCreator.UsernameStatus.Ok) {
                        registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
                        return@launch
                    }

                    val resultDomain = accountCreator.setDomain(realm)
                    if (resultDomain != AccountCreator.DomainStatus.Ok) {
                        registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
                        return@launch
                    }

                    accountCreator.displayName = ""
                    accountCreator.transport = loginTransport

                    val proxyConfig: ProxyConfig? = accountCreator.createProxyConfig()
                    proxyConfigToCheck = proxyConfig

                    if (proxyConfig == null) {
                        registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
                        return@launch
                    }

                    val transportParam = loginTransport.name.lowercase()
                    proxyConfig.edit()
                    proxyConfig.serverAddr = "sip:$realm:$loginPort;transport=$transportParam"
                    proxyConfig.conferenceFactoryUri = "sip:conference-factory@$realm"
                    proxyConfig.contactUriParameters = "app-login-type=cans"
                    proxyConfig.done()

                    if (!core.proxyConfigList.contains(proxyConfig)) {
                        core.addProxyConfig(proxyConfig)
                    }

                    corePreferences.loginInfo = corePreferences.loginInfo.copy(logInType = LogInType.ACCOUNT.value)

                    corePreferences.keepServiceAlive = false
                    coreContext.notificationsManager.startForeground()

                } catch (e: Exception) {
                    registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
                    return@launch
                }

            } catch (e: Exception) {
                registerListeners.forEach { it.onRegistration(RegisterState.FAIL) }
                return@launch
            }
        }
    }

    override fun configureChatSettings(username: String?) {
        val currentUser = if (username.isNullOrEmpty()) "default" else username
        val context = coreContext.context

        val dbName = "${currentUser}-chats.db"
        val dbFile = File(context.filesDir, dbName)
        val dbPath = dbFile.absolutePath

        sdkScope.launch {
            configureChatMutex.withLock {
                if (core.globalState == org.linphone.core.GlobalState.On &&
                    core.config.getString("storage", "uri", "") == dbPath
                ) {
                    return@withLock
                }

                // Before the snapshot and the stop: a pending removal would otherwise survive the
                // restart (account saved with register off) and come back.
                finishPendingAccountRemovals("Core restart for chat database")

                val previousProxyList = core.proxyConfigList.toList()
                val previousAuthList = core.authInfoList.toList()

                core.removeListener(coreListenerStub)
                if (core.globalState != org.linphone.core.GlobalState.Off) {
                    try {
                        core.stop()
                        kotlinx.coroutines.delay(300)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error stopping core: ${e.message}")
                    }
                }

                val config = core.config
                config.setString("storage", "backend", "sqlite")
                config.setString("storage", "uri", dbPath)
                config.setString("misc", "chat_database_path", dbPath)
                config.setString("call_logs", "database_path", dbPath)
                config.setBool("misc", "load_chat_rooms_from_db", true)
                config.setBool("misc", "store_chat_logs", true)
                config.setBool("misc", "chat_rooms_enabled", true)
                config.setBool("misc", "hide_chat_rooms_from_removed_proxies", false)
                config.setBool("misc", "hide_empty_chat_rooms", false)
                config.setBool("misc", "group_chat_supported", false)
                config.setString("misc", "file_transfer_protocol", "https")
                core.fileTransferServer = DEFAULT_FILE_TRANSFER_SERVER
                core.maxSizeForAutoDownloadIncomingFiles = -1
                core.imdnToEverybodyThreshold = 1

                try {
                    core.start()
                    repeat(10) { core.iterate() }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to restart core: ${e.message}")
                }

                if (core.accountList.isEmpty() && previousProxyList.isNotEmpty()) {
                    previousAuthList.forEach {
                        try {
                            core.addAuthInfo(it)
                        } catch (e: Exception) {
                        }
                    }
                    previousProxyList.forEach {
                        try {
                            core.addProxyConfig(it)
                        } catch (e: Exception) {
                        }
                    }
                }

                val targetAccount = core.accountList.find {
                    it.params.identityAddress?.username?.equals(currentUser, ignoreCase = true) == true
                }

                if (targetAccount != null) {
                    core.defaultAccount = targetAccount
                }

                core.addListener(coreListenerStub)
                core.isNetworkReachable = true
                core.refreshRegisters()

                core.config.sync()

                repeat(5) { core.iterate() }
            } // end configureChatMutex.withLock
        }
    }

    private fun hasValidConferenceFactory(): Boolean {
        val factoryUri = core.defaultAccount?.params?.conferenceFactoryUri
        return !factoryUri.isNullOrEmpty()
    }

    override fun getOrCreateChatRoom(peerUri: String): ChatRoom? {
        val defaultAccount = core.defaultAccount
        val localAddress = defaultAccount?.params?.identityAddress ?: return null

        var remoteAddress = core.interpretUrl(peerUri)
        if (remoteAddress == null) {
            try {
                val domain = localAddress.domain
                val finalUri = if (!peerUri.contains("@")) "sip:$peerUri@$domain" else peerUri
                remoteAddress = Factory.instance().createAddress(finalUri)
            } catch (e: Exception) {
                Log.e(TAG, "Address creation failed: ${e.message}")
            }
        }

        if (remoteAddress == null) return null

        remoteAddress.clean()
        if (remoteAddress.username == localAddress.username) {
            return null
        }

        var room = core.getChatRoom(remoteAddress, localAddress)

        if (room == null) {
            room = if (hasValidConferenceFactory()) {
                try {
                    val params = core.createDefaultChatRoomParams()
                    params.backend = ChatRoom.Backend.FlexisipChat
                    params.isGroupEnabled = false
                    core.createChatRoom(params, localAddress, arrayOf(remoteAddress))
                } catch (e: Exception) {
                    Log.e(TAG, "FlexisipChat room creation failed, falling back to Basic: ${e.message}", e)
                    val fallbackParams = core.createDefaultChatRoomParams()
                    fallbackParams.backend = ChatRoom.Backend.Basic
                    fallbackParams.isGroupEnabled = false
                    core.createChatRoom(fallbackParams, localAddress, arrayOf(remoteAddress))
                }
            } else {
                val params = core.createDefaultChatRoomParams()
                params.backend = ChatRoom.Backend.Basic
                params.isGroupEnabled = false
                core.createChatRoom(params, localAddress, arrayOf(remoteAddress))
            }
        }

        room?.markAsRead()

        return room
    }

    override fun sendTextMessage(peerUri: String, text: String) {
        val room = getOrCreateChatRoom(peerUri) ?: return
        val message = room.createMessage(text)

        message.addListener(object : ChatMessageListenerStub() {
            override fun onMsgStateChanged(msg: ChatMessage, state: ChatMessage.State) {
                if (state == ChatMessage.State.Delivered ||
                    state == ChatMessage.State.NotDelivered ||
                    state == ChatMessage.State.FileTransferError ||
                    state == ChatMessage.State.DeliveredToUser ||
                    state == ChatMessage.State.Displayed
                ) {

                    msg.removeListener(this)
                }
            }
        })

        message.send()
    }

    override fun sendImageMessage(peerUri: String, filePath: String) {
        val room = getOrCreateChatRoom(peerUri) ?: return

        val actualFile = File(filePath)
        if (!actualFile.exists()) {
            return
        }

        val message = room.createEmptyMessage()
        val content = Factory.instance().createContent()
        content.type = "image"
        content.subtype = filePath.substringAfterLast(".", "jpeg")
        content.name = actualFile.name
        content.filePath = filePath

        message.addFileContent(content)
        message.addCustomHeader("X-Local-Filename", actualFile.name)
        message.send()
    }

    override fun updateCurrentLoginTypeFromAccount() {
        val defaultAccount = core.defaultAccount
        if (defaultAccount != null) {
            val contactParams = defaultAccount.params.contactUriParameters
            val typeParam = contactParams?.split(";")
                ?.find { it.trim().startsWith("app-login-type=") }
                ?.substringAfter("=")
            val type = when (typeParam) {
                "sip" -> LogInType.SIP.value
                "okta" -> LogInType.OKTA.value
                "cans" -> LogInType.ACCOUNT.value
                else -> ""
            }

            val loginInfo = cansCenter().corePreferences.loginInfo
            val newLoginInfo = loginInfo.copy(logInType = type)

            cansCenter().corePreferences.loginInfo = newLoginInfo
        } else {
            val loginInfo = cansCenter().corePreferences.loginInfo
            val newLoginInfo = loginInfo.copy(logInType = "")
            cansCenter().corePreferences.loginInfo = newLoginInfo
        }
    }

    override fun checkSessionCansLogin(callback: (SessionStatus) -> Unit) {
        val loginType = corePreferences.loginInfo.logInType

        if (core.accountList.isEmpty() || loginType != LogInType.ACCOUNT.value) {
            callback(SessionStatus.NO_SESSION)
            return
        }

        val accountToUse = core.defaultAccount ?: core.accountList.firstOrNull()
        val identity = accountToUse?.params?.identityAddress
        val username = identity?.username
        val domain = identity?.domain

        if (username.isNullOrEmpty() || domain.isNullOrEmpty()) {
            callback(SessionStatus.NO_SESSION)
            return
        }

        var accessToken = corePreferences.getAccessToken("$username@$domain")
        var domainUuid = corePreferences.getDomainUUID("$username@$domain")

        if (accessToken.isNullOrEmpty()) {
            val server = accountToUse.params?.serverAddress
            if (server != null) {
                val keyAddress = "$username@${server.domain}"
                accessToken = corePreferences.getAccessToken(keyAddress)
                domainUuid = corePreferences.getDomainUUID(keyAddress)
            }
        }

        val apiURL = corePreferences.apiLoginURL ?: ""

        if (accessToken.isNullOrEmpty() || domainUuid.isNullOrEmpty()) {
            callback(SessionStatus.EXPIRED)
            return
        }

        sdkBackgroundScope.launch {
            try {
                val loginManager = LoginBcryptManager(apiURL)

                val response = withContext(Dispatchers.IO) {
                    loginManager.getLoginAccount(accessToken, domainUuid, true)
                }

                withContext(Dispatchers.Main) {
                    if (response.code() == 401 || response.code() == 403) {
                        callback(SessionStatus.EXPIRED)
                    } else {
                        callback(SessionStatus.VALID)
                    }
                }
            } catch (e: Exception) {
                callback(SessionStatus.VALID)
            }
        }
    }

    override fun deleteMessage(peerUri: String, msgId: String) {
        val room = getOrCreateChatRoom(peerUri)
        if (room != null) {
            val history = room.getHistory(0)
            val messageToDelete = history.find {
                it.messageId == msgId || it.getCustomHeader("X-Request-ID") == msgId
            }

            if (messageToDelete != null) {
                room.deleteMessage(messageToDelete)
                Log.d(TAG, "Deleted message from Linphone DB: $msgId")
            }
        }
    }

    private fun clearAccountTokens(acc: Account) {
        val username = acc.params.identityAddress?.username ?: ""
        val domain = acc.params.identityAddress?.domain ?: ""
        val serverDomain = acc.params.serverAddress?.domain ?: ""

        val sipAddress = "$username@$domain"
        corePreferences.setAccessToken(sipAddress, null)
        corePreferences.setDomainUUID(sipAddress, null)
        corePreferences.setSignInUser(sipAddress, null)

        if (serverDomain.isNotEmpty() && serverDomain != domain) {
            val serverSipAddress = "$username@$serverDomain"
            corePreferences.setAccessToken(serverSipAddress, null)
            corePreferences.setDomainUUID(serverSipAddress, null)
            corePreferences.setSignInUser(serverSipAddress, null)
        }
    }

    override fun getSignInUser(sipAddress: String): String? =
        corePreferences.getSignInUser(sipAddress)

    override fun makeVideoCall(number: String) {
        val address = core.interpretUrl(number) ?: return
        val params = core.createCallParams(null)
        params?.isVideoEnabled = true
        params?.isAudioMulticastEnabled = false
        params?.videoDirection = org.linphone.core.MediaDirection.SendRecv
        core.isVideoPreviewEnabled = true

        if (params != null) {
            core.inviteAddressWithParams(address, params)
        }
    }

    override fun acceptVideoCall() {
        try {
            val call = core.currentCall ?: core.calls.firstOrNull()
            if (call != null) {
                val params = core.createCallParams(call)
                params?.isVideoEnabled = true
                params?.videoDirection = org.linphone.core.MediaDirection.SendRecv
                call.acceptWithParams(params)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error accepting video call", e)
        }
    }

    override fun switchCamera() {
        try {
            coreContext.switchCamera()
        } catch (e: Exception) {
            Log.e(TAG, "Error switching camera", e)
        }
    }

    private inline fun safelyUpdateVideoWindow(windowType: String, updateBlock: () -> Unit) {
        runCatching {
            updateBlock()
        }.onFailure { e ->
            Log.e(TAG, "Error setting $windowType window: ${e.message}", e)
        }
    }

    override fun updateVideoWindows(remoteView: Any?, localPreview: Any?) {
        safelyUpdateVideoWindow("remote video") {
            if (core.nativeVideoWindowId !== remoteView) {
                core.nativeVideoWindowId = remoteView
            }
        }

        safelyUpdateVideoWindow("preview") {
            if (core.nativePreviewWindowId !== localPreview) {
                core.nativePreviewWindowId = localPreview
            }
        }
    }

    override fun enableVideoSettings(enabled: Boolean) {
        // Get a copy of the current policy
        val policy = core.videoActivationPolicy

        // Modify the properties on our copy
        policy.automaticallyAccept = enabled
        policy.automaticallyInitiate = enabled

        // Set it back to the core so Linphone actually applies it
        core.videoActivationPolicy = policy

        core.isVideoCaptureEnabled = enabled
        core.isVideoDisplayEnabled = enabled
        core.isVideoPreviewEnabled = enabled

        core.preferredVideoDefinition = Factory.instance().createVideoDefinition(1280, 720)
        core.isAudioMulticastEnabled = true
    }
}

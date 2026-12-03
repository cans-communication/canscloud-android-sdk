/*
 * Copyright (c) 2010-2020 Belledonne Communications SARL.
 *
 * This file is part of linphone-android
 * (see https://www.linphone.org).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package cc.cans.canscloud.sdk.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import cc.cans.canscloud.sdk.R
import cc.cans.canscloud.sdk.callback.CansListenerStub
import cc.cans.canscloud.sdk.compatibility.Compatibility
import cc.cans.canscloud.sdk.core.CoreContextSDK.Companion.cansCenter
import cc.cans.canscloud.sdk.models.CallState
import org.linphone.core.*
import org.linphone.core.tools.Log

class NotificationsManager(private val context: Context) {
    companion object {
        private const val SERVICE_NOTIF_ID = 1
    }

    private val notificationManager: NotificationManagerCompat by lazy {
        NotificationManagerCompat.from(context)
    }

    private var currentForegroundServiceNotificationId: Int = 0
    private var serviceNotification: Notification? = null

    var service: CoreService? = null
    lateinit var callState: CallState

    /**
     * Android 14+ call foreground types fix (re-typing, re-arm, no stop during calls).
     *
     * Below API 34, typeless startForeground gets all manifest types. To prevent
     * Android 12 regressions (e.g., Galaxy A31 SM-A315G), keep 3.1.3 behavior below API 34.
     */
    private val usesCallForegroundTypes: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    // Adds required active call foreground types (`MICROPHONE` and `CAMERA` for video calls) to prevent Android 14+ background recording silences. Triggered after user actions (dial/answer) and activity resumptions while visible; retries on subsequent resumes if refused (e.g., headset answers with screen off). No-ops if all types are already held.
    //
    // Runs on every API level. Below 34 it reposts (typeless, so every manifest type) only when
    // the service doesn't hold MICROPHONE, which includes "not foreground at all": Linphone's
    // AndroidPlatformHelper stops the foreground notification of a service started with no call
    // ("shut it down quickly after") but its CoreService still thinks it is foreground, so the
    // next call never calls showForegroundServiceNotification(). Without this the whole call runs
    // with no foreground service and Android 11-13 silence the mic once the screen locks
    // (device-seen on a Galaxy A12 / Android 12, 2026-12-03).
    fun startActiveCallForeground() {
        if (cansCenter().core.callsNb == 0) return
        val coreService = service
        if (coreService == null) {
            Log.w("[Notifications Manager] No CoreService yet, can't add the call types to the foreground service")
            return
        }
        // The held types can be stale (see Compatibility.isServiceForeground), so ask whether
        // the service is foreground at all and force a repost when it isn't.
        val isForeground = Compatibility.isServiceForeground(coreService)
        if (!isForeground) {
            Log.w("[Notifications Manager] Call in progress but the service isn't foreground, starting it as foreground again")
        } else if (!usesCallForegroundTypes) {
            if (Compatibility.serviceHoldsMicrophone(coreService)) return
            Log.w("[Notifications Manager] Call in progress but the service doesn't hold MICROPHONE, starting it as foreground again")
        }
        applyCallForegroundTypes(coreService, force = !isForeground)
    }

    // Re-arms `CoreService.onStartCommand` during active calls with full foreground call types (preventing `PHONE_CALL`-only resets that would drop `MICROPHONE`/`CAMERA`). Returns false if no calls exist or below API 34 (falling back to `PHONE_CALL`-only re-arm).
    fun rearmCallForeground(coreService: CoreService): Boolean {
        if (!usesCallForegroundTypes) return false
        if (cansCenter().core.callsNb == 0) return false
        val (notifId, notification) = currentForegroundNotification(coreService)
        val (ringingOnly, isVideoCall) = callsForegroundState()
        val rearmed = Compatibility.rearmActiveCallForegroundService(
            coreService,
            notifId,
            notification,
            ringingOnly,
            isVideoCall,
        )
        if (rearmed) currentForegroundServiceNotificationId = notifId
        Log.i("[Notifications Manager] Call foreground service re-armed with the call types=[$rearmed]")
        return rearmed
    }

    private fun applyCallForegroundTypes(coreService: CoreService, force: Boolean): Boolean {
        val (notifId, notification) = currentForegroundNotification(coreService)
        val (ringingOnly, isVideoCall) = callsForegroundState()
        currentForegroundServiceNotificationId = notifId
        val complete = Compatibility.startActiveCallForegroundService(
            coreService,
            notifId,
            notification,
            ringingOnly,
            isVideoCall,
            force,
        )
        if (force || !complete) {
            Log.i("[Notifications Manager] Call foreground service holds every type the calls can use=[$complete]")
        }
        return complete
    }

    // Tracks the active service notification ID and instance, ensuring re-typings repost the identical notification without visual disruption. Falls back to the service's own defaults if unassigned.
    private fun currentForegroundNotification(coreService: CoreService): Pair<Int, Notification> {
        val notifId = currentForegroundServiceNotificationId.takeIf { it != 0 } ?: SERVICE_NOTIF_ID
        val notification = coreService.postedNotification(notifId)
            ?: serviceNotification.takeIf { currentForegroundServiceNotificationId == SERVICE_NOTIF_ID }
            ?: coreService.buildServiceNotification()
        return notifId to notification
    }

    /** (every call is still ringing, a call that isn't ringing uses video) */
    private fun callsForegroundState(): Pair<Boolean, Boolean> {
        val calls = cansCenter().core.calls
        val ringing = { call: Call ->
            call.state == Call.State.IncomingReceived ||
                    call.state == Call.State.IncomingEarlyMedia ||
                    call.state == Call.State.PushIncomingReceived
        }
        val ringingOnly = calls.isNotEmpty() && calls.all(ringing)
        val isVideoCall = calls.any { call ->
            !ringing(call) && try {
                call.currentParams.isVideoEnabled || call.params.isVideoEnabled
            } catch (e: Exception) {
                false
            }
        }
        return ringingOnly to isVideoCall
    }

    // Re-types the service after the last call ends (reverting active `MICROPHONE`/`CAMERA` types back to standard call-free foreground types like `PHONE_CALL` and keep-alives) while reposting the identical active notification.
    private fun releaseCallForegroundTypes(coreService: CoreService) {
        if (cansCenter().core.callsNb > 0 || currentForegroundServiceNotificationId == 0) return
        val (notifId, notification) = currentForegroundNotification(coreService)
        if (!Compatibility.releaseCallForegroundTypes(coreService, notifId, notification)) return
        Log.i("[Notifications Manager] Last call ended, call types dropped from the foreground service")
        if (cansCenter().corePreferences.keepServiceAlive) {
            startForegroundToKeepAppAlive(coreService, false)
        }
    }

    /* Service related */

    fun startForeground() {
        val serviceChannel = cansCenter().context.getString(R.string.notification_channel_service_id)
        if (Compatibility.getChannelImportance(
                notificationManager,
                serviceChannel
            ) == NotificationManagerCompat.IMPORTANCE_NONE
        ) {
            Log.w("[Notifications Manager] Service channel is disabled!")
            return
        }

        val coreService = service
        if (coreService != null) {
            startForeground(coreService)
        } else {
            Log.w(
                "[Notifications Manager] Can't start service as foreground without a service, starting it now",
            )
            val intent = Intent()
            intent.setClass(cansCenter().context, CoreService::class.java)
            intent.putExtra("StartForeground", true)
            try {
                cansCenter().context.startForegroundService(intent)
            } catch (ise: IllegalStateException) {
                Log.e("[Notifications Manager] Failed to start Service: $ise")
            } catch (se: SecurityException) {
                Log.e("[Notifications Manager] Failed to start Service: $se")
            }
        }
    }

    private var listeners = mutableListOf<CansListenerStub>()

    fun startCallForeground(coreService: CoreService) {
        service = coreService
        when {
            currentForegroundServiceNotificationId != 0 -> {
                if (currentForegroundServiceNotificationId != SERVICE_NOTIF_ID) {
                    Log.e(
                        "[Notifications Manager] There is already a foreground service notification [$currentForegroundServiceNotificationId]",
                    )
                } else {
                    Log.i(
                        "[Notifications Manager] There is already a foreground service notification, no need to use the call notification to keep Service alive",
                    )
                }
            }

            cansCenter().core.callsNb > 0 -> {
                // When this method will be called, we won't have any notification yet
                val call = cansCenter().core.currentCall ?: cansCenter().core.calls[0]
                when (call.state) {
                    Call.State.IncomingEarlyMedia, Call.State.IncomingReceived -> {
                        setListenerCall(CallState.IncomingCall)
                    }

                    Call.State.OutgoingInit -> {
                        setListenerCall(CallState.StartCall)
                    }

                    Call.State.OutgoingProgress -> {
                        setListenerCall(CallState.CallOutgoing)
                    }

                    Call.State.StreamsRunning -> {
                        setListenerCall(CallState.StreamsRunning)
                    }

                    Call.State.Connected -> {
                        setListenerCall(CallState.Connected)
                    }

                    Call.State.Error -> {
                        setListenerCall(CallState.Error)
                    }

                    Call.State.End -> {
                        setListenerCall(CallState.CallEnd)
                    }

                    Call.State.Released -> {
                        setListenerCall(CallState.MissCall)
                    }

                    else -> {
                        setListenerCall(CallState.Unknown)
                    }
                }
            }
        }
    }

    private fun setListenerCall(callState: CallState) {
        this.callState = callState
        listeners.forEach { it.onCallState(callState) }
    }

    private fun startForeground(coreService: CoreService) {
        service = coreService

        val notification = serviceNotification ?: createServiceNotification()
        if (notification == null) {
            Log.e(
                "[Notifications Manager] Failed to create service notification, aborting foreground service!",
            )
            return
        }

        currentForegroundServiceNotificationId = SERVICE_NOTIF_ID
        Log.i(
            "[Notifications Manager] Starting service as foreground [$currentForegroundServiceNotificationId]",
        )

        // During a call (ringing included) apply the call types for its state, never the "no
        // call" DATA_SYNC mask; a refused attempt keeps the types already held.
        if (usesCallForegroundTypes && cansCenter().core.callsNb > 0) {
            applyCallForegroundTypes(coreService, force = true)
            return
        }

        Compatibility.startDataSyncForegroundService(
            coreService,
            currentForegroundServiceNotificationId,
            notification,
            false,
        )
    }

    fun startForegroundToKeepAppAlive(
        coreService: CoreService,
        useAutoStartDescription: Boolean = true,
    ) {
        service = coreService

        val notification = serviceNotification ?: createServiceNotification()
        if (notification == null) {
            Log.e(
                "[Notifications Manager] Failed to create service notification, aborting foreground service!",
            )
            return
        }

        currentForegroundServiceNotificationId = SERVICE_NOTIF_ID
        Log.i(
            "[Notifications Manager] Starting service as foreground [$currentForegroundServiceNotificationId]",
        )

        // During a call keep the call types; the "no call" mask (DATA_SYNC only) would replace them.
        if (usesCallForegroundTypes && cansCenter().core.callsNb > 0) {
            applyCallForegroundTypes(coreService, force = true)
            return
        }

        Compatibility.startDataSyncForegroundService(
            coreService,
            currentForegroundServiceNotificationId,
            notification,
            false,
        )
    }

    private fun startForeground(
        notificationId: Int,
        callNotification: Notification,
        isCallActive: Boolean,
    ) {
        val coreService = service
        if (coreService != null && (currentForegroundServiceNotificationId == 0 || currentForegroundServiceNotificationId == notificationId)) {
            Log.i(
                "[Notifications Manager] Starting service as foreground using call notification [$notificationId]",
            )
            try {
                currentForegroundServiceNotificationId = notificationId

                Compatibility.startCallForegroundService(
                    coreService,
                    currentForegroundServiceNotificationId,
                    callNotification,
                    isCallActive,
                )
            } catch (e: Exception) {
                Log.e("[Notifications Manager] Foreground service wasn't allowed! $e")
                currentForegroundServiceNotificationId = 0
            }
        } else {
            Log.w(
                "[Notifications Manager] Can't start foreground service using notification id [$notificationId] (current foreground service notification id is [$currentForegroundServiceNotificationId]) and service [$coreService]",
            )
        }
    }

    fun stopForegroundNotification() {
        if (service != null) {
            Log.i("[Notifications Manager] Stopping service as foreground [$currentForegroundServiceNotificationId]")
            service?.stopForeground(true)
            currentForegroundServiceNotificationId = 0
        }
    }

    fun stopForegroundNotificationIfPossible() {
        if (usesCallForegroundTypes && cansCenter().core.callsNb > 0) {
            // e.g. the post-boot/push delayed check firing while a call is up: stopping would
            // drop MICROPHONE and the far end would hear silence once the screen goes off.
            Log.i("[Notifications Manager] Call in progress, keeping the foreground service")
            return
        }
        if (service != null && currentForegroundServiceNotificationId == SERVICE_NOTIF_ID && !cansCenter().corePreferences.keepServiceAlive) {
            Log.i("[Notifications Manager] Stopping auto-started service notification [$currentForegroundServiceNotificationId]")
            stopForegroundNotification()
        }
    }

    fun stopCallForeground() {
        val coreService = service ?: return
        if (currentForegroundServiceNotificationId != SERVICE_NOTIF_ID && !cansCenter().corePreferences.keepServiceAlive) {
            Log.i("[Notifications Manager] Stopping call notification [$currentForegroundServiceNotificationId] used as foreground service")
            stopForegroundNotification()
        } else {
            releaseCallForegroundTypes(coreService)
        }
    }

    private fun createServiceNotification(): Notification? {
        createNotificationChannel()
        val notification = NotificationCompat.Builder(context, "ForegroundServiceChannel")
            .setContentTitle("Service Running")
            .setContentText(cansCenter().context.getString(R.string.service_description))
            .setSmallIcon(R.drawable.topbar_call_notification)

        serviceNotification = notification.build()
        return serviceNotification
    }

    private fun createNotificationChannel() {
        val serviceChannel = NotificationChannel(
            "ForegroundServiceChannel",
            "Foreground Service Channel",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            enableVibration(false)
            vibrationPattern = null
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(serviceChannel)
    }
}

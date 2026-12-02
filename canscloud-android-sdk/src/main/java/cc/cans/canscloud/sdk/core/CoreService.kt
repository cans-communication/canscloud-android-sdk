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
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import cc.cans.canscloud.sdk.R
import cc.cans.canscloud.sdk.compatibility.Compatibility
import cc.cans.canscloud.sdk.core.CoreContextSDK.Companion.cansCenter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.linphone.core.tools.Log
import org.linphone.core.tools.service.CoreService

class CoreService : CoreService() {
    // Pinned to Dispatchers.Main.immediate: Linphone's AndroidPlatformHelper binds its Core
    // thread to the Looper active when the Core was started (the app's main thread, since
    // config() runs from Application.onCreate()) and drives its own core.iterate() scheduling
    // on that same Looper. Anything touching the Core must stay on this thread.
    private val serviceScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    override fun onCreate() {
        // Must run before super.onCreate(): Android 8+ requires startForeground() within 5s,
        // and super.onCreate() blocks on Linphone JNI init long enough to blow that window
        // (ForegroundServiceDidNotStartInTimeException).
        startEarlyForeground()
        super.onCreate()
        cansCenter().coreContext.notificationsManager.service = this
        Log.i("[Service] Created")
    }

    private fun startEarlyForeground() {
        val notification = buildServiceNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(SERVICE_NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
            } else {
                startForeground(SERVICE_NOTIF_ID, notification)
            }
        } catch (e: Exception) {
            Log.e("[Service] Failed to start early foreground: $e")
        }
    }

    // Adds `MICROPHONE` (and `CAMERA` if granted) to service foreground types for live calls via `NotificationsManager.startActiveCallForeground`. Reuses `startEarlyForeground`'s notification without altering screen UI.
    fun startActiveCallForeground(): Boolean {
        return Compatibility.startActiveCallForegroundService(this, SERVICE_NOTIF_ID, buildServiceNotification())
    }

    private fun buildServiceNotification(): Notification {
        val channelId = getString(R.string.notification_channel_service_id)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channelName = getString(R.string.notification_channel_service_name)
            nm?.createNotificationChannel(
                NotificationChannel(channelId, channelName, NotificationManager.IMPORTANCE_LOW).apply {
                    enableVibration(false)
                    enableLights(false)
                    setShowBadge(false)
                },
            )
        }
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(R.string.notification_channel_service_name))
            .setContentText(getString(R.string.service_description))
            .setSmallIcon(R.drawable.topbar_call_notification)
            .setOngoing(true)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Defensive re-arm of the 5-second startForeground() rule: covers the service already
        // running (onCreate skipped) and cases where a later startForeground() call silently
        // fails (e.g. missing DATA_SYNC type on Android 15+). Uses PHONE_CALL type, which is
        // always declared. During a call that already holds MICROPHONE, re-apply the call types
        // instead: a PHONE_CALL-only startForeground() would drop MICROPHONE and silence the
        // microphone as soon as the screen goes off.
        val keptCallTypes = cansCenter().coreContext.notificationsManager.hasActiveCallForeground() &&
                startActiveCallForeground()
        if (!keptCallTypes) {
            startEarlyForeground()
        }

        if (cansCenter().corePreferences.keepServiceAlive) {
            Log.i("[Service] Starting as foreground to keep app alive in background")
            cansCenter().coreContext.notificationsManager.startForegroundToKeepAppAlive(this, false)
        } else if (intent?.extras?.get("StartForeground") == true) {
            Log.i("[Service] Starting as foreground due to device boot or app update")
            cansCenter().coreContext.notificationsManager.startForegroundToKeepAppAlive(this, true)
            cansCenter().coreContext.checkIfForegroundServiceNotificationCanBeRemovedAfterDelay(5000)
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun createServiceNotificationChannel() {
        // Done elsewhere
    }

    override fun showForegroundServiceNotification(isVideoCall: Boolean) {
        Log.i("[Service] Starting service as foreground")
        cansCenter().coreContext.notificationsManager.startCallForeground(this)
    }

    override fun hideForegroundServiceNotification() {
        Log.i("[Service] Stopping service as foreground")
        cansCenter().coreContext.notificationsManager.stopCallForeground()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Hang up any live call before the keepServiceAlive check below: that flag only governs
        // whether registration/incoming-call listening survives the swipe-away, not active
        // calls. Doing it here — not just in the app-side CallActionService.onTaskRemoved —
        // avoids a race where core.stop() below tears down the SIP transport before a
        // queued BYE can flush, silently orphaning the call.
        val hadActiveCalls = cansCenter().core.callsNb > 0
        if (hadActiveCalls) {
            Log.i("[Service] Task removed with active call(s), terminating")
            cansCenter().terminateAllCalls()
        }

        if (!cansCenter().corePreferences.keepServiceAlive) {
            if (cansCenter().core.isInBackground) {
                if (hadActiveCalls) {
                    // core.terminateAllCalls() only queues the BYE; give it a short bounded,
                    // non-blocking window to actually reach the network before stopping the
                    // Core, without stalling the main/Core thread with Thread.sleep().
                    stopCoreAfterCallsEnd()
                } else {
                    Log.i("[Service] Task removed, stopping Core")
                    cansCenter().coreContext.stop()
                }
            } else {
                Log.w("[Service] Task removed but Core in not in background, skipping")
            }
        } else {
            Log.i("[Service] Task removed but we were asked to keep the service alive, so doing nothing")
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun stopCoreAfterCallsEnd() {
        serviceScope.launch {
            val core = cansCenter().core
            val deadline = SystemClock.elapsedRealtime() + CALL_TERMINATION_GRACE_PERIOD_MS
            while (core.callsNb > 0 && SystemClock.elapsedRealtime() < deadline) {
                core.iterate()
                delay(CALL_TERMINATION_POLL_INTERVAL_MS)
            }
            if (core.callsNb > 0) {
                Log.w("[Service] Task removed, call(s) still active after grace period, stopping anyway")
            }
            Log.i("[Service] Task removed, stopping Core")
            cansCenter().coreContext.stop()
        }
    }

    override fun onDestroy() {
        Log.i("[Service] Stopping")
        serviceScope.cancel()
        cansCenter().coreContext.notificationsManager.service = null
        try {
            super.onDestroy()
        } catch (e: IllegalArgumentException) {
            if (e.message.orEmpty().contains("Receiver not registered", ignoreCase = true)) {
                Log.w("[Service] onDestroy: receiver not registered, ignoring", e)
            } else {
                Log.e("[Service] onDestroy: unexpected IllegalArgumentException", e)
                throw e
            }
        }
    }

    companion object {
        private const val SERVICE_NOTIF_ID = 1
        private const val CALL_TERMINATION_GRACE_PERIOD_MS = 1000L
        private const val CALL_TERMINATION_POLL_INTERVAL_MS = 50L
    }
}

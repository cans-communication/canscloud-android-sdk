/*
 * Copyright (c) 2010-2023 Belledonne Communications SARL.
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
package cc.cans.canscloud.sdk.compatibility

import android.annotation.TargetApi
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.provider.Settings
import androidx.annotation.Keep
import androidx.core.content.ContextCompat
import cc.cans.canscloud.sdk.utils.PermissionHelper
import org.linphone.core.tools.Log

@TargetApi(34)
class Api34Compatibility {
    @Keep
    companion object {
        fun hasFullScreenIntentPermission(context: Context): Boolean {
            val notificationManager = context.getSystemService(NotificationManager::class.java) as NotificationManager
            // See https://developer.android.com/reference/android/app/NotificationManager#canUseFullScreenIntent%28%29
            return notificationManager.canUseFullScreenIntent()
        }

        fun requestFullScreenIntentPermission(context: Context) {
            val intent = Intent()
            // See https://developer.android.com/reference/android/provider/Settings#ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT
            intent.action = Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT
            intent.data = Uri.parse("package:${context.packageName}")
            intent.addFlags(Intent.FLAG_ACTIVITY_NO_HISTORY)
            ContextCompat.startActivity(context, intent, null)
        }

        fun startCallForegroundService(
            service: Service,
            notifId: Int,
            notif: Notification,
            isCallActive: Boolean,
        ) {
            val mask = if (isCallActive) {
                Log.i(
                    "[Api34 Compatibility] Trying to start service as foreground using at least FOREGROUND_SERVICE_TYPE_PHONE_CALL",
                )
                var computeMask = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                if (PermissionHelper.singletonHolder().get().hasCameraPermission()) {
                    Log.i(
                        "[Api34 Compatibility] CAMERA permission has been granted, adding FOREGROUND_SERVICE_TYPE_CAMERA",
                    )
                    computeMask = computeMask or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                }
                if (PermissionHelper.singletonHolder().get().hasRecordAudioPermission()) {
                    Log.i(
                        "[Api34 Compatibility] RECORD_AUDIO permission has been granted, adding FOREGROUND_SERVICE_TYPE_MICROPHONE",
                    )
                    computeMask = computeMask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                computeMask
            } else {
                Log.i(
                    "[Api34 Compatibility] Trying to start service as foreground using only FOREGROUND_SERVICE_TYPE_PHONE_CALL because call isn't active yet",
                )
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            }

            try {
                service.startForeground(
                    notifId,
                    notif,
                    mask,
                )
            } catch (fssnae: ForegroundServiceStartNotAllowedException) {
                Log.e("[Api34 Compatibility] Can't start service as foreground! $fssnae")
            } catch (se: SecurityException) {
                Log.e("[Api34 Compatibility] Can't start service as foreground! $se")
            } catch (e: Exception) {
                Log.e("[Api34 Compatibility] Can't start service as foreground! $e")
            }
        }

        // Re-types the running call service with `MICROPHONE` (and `CAMERA` if granted) to prevent Android 14+ background recording silences ("App op 27 missing"). Must be invoked from a user action while visible; returns true if `MICROPHONE` is acquired.
        fun startActiveCallForegroundService(
            service: Service,
            notifId: Int,
            notif: Notification,
        ): Boolean {
            val permissions = PermissionHelper.singletonHolder().get()
            // Keep whatever the service already holds (e.g. CAMERA on a video call): the
            // camera-less retry below must not drop a type, only fail to add one.
            val held = service.foregroundServiceType.takeIf { it > 0 } ?: 0
            var mask = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or held
            if (permissions.hasRecordAudioPermission()) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                Log.w("[Api34 Compatibility] RECORD_AUDIO not granted, call service can't hold FOREGROUND_SERVICE_TYPE_MICROPHONE")
            }
            val maskWithCamera = if (permissions.hasCameraPermission()) {
                mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            } else {
                mask
            }
            if (!tryStartForeground(service, notifId, notif, maskWithCamera) && maskWithCamera != mask) {
                // CAMERA is refused on its own in some states; keep the microphone at least.
                Log.w("[Api34 Compatibility] Retrying call service foreground without FOREGROUND_SERVICE_TYPE_CAMERA")
                tryStartForeground(service, notifId, notif, mask)
            }
            // Success means MICROPHONE is actually held, so a caller retries later (e.g. after
            // RECORD_AUDIO is granted mid-call) instead of treating a PHONE_CALL-only typing as done.
            return (service.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0
        }

        private fun tryStartForeground(
            service: Service,
            notifId: Int,
            notif: Notification,
            mask: Int,
        ): Boolean {
            return try {
                service.startForeground(notifId, notif, mask)
                Log.i(
                    "[Api34 Compatibility] Call service foreground types requested [0x${Integer.toHexString(mask)}], now [0x${
                        Integer.toHexString(
                            service.foregroundServiceType
                        )
                    }]",
                )
                true
            } catch (fssnae: ForegroundServiceStartNotAllowedException) {
                Log.e("[Api34 Compatibility] Can't type call service [0x${Integer.toHexString(mask)}]! $fssnae")
                false
            } catch (se: SecurityException) {
                Log.e("[Api34 Compatibility] Can't type call service [0x${Integer.toHexString(mask)}]! $se")
                false
            } catch (e: Exception) {
                Log.e("[Api34 Compatibility] Can't type call service [0x${Integer.toHexString(mask)}]! $e")
                false
            }
        }

        fun startDataSyncForegroundService(
            service: Service,
            notifId: Int,
            notif: Notification,
            isCallActive: Boolean,
        ) {
            val mask = if (isCallActive) {
                // No DATA_SYNC during a call: PHONE_CALL already covers it, and a host may strip
                // dataSync from its merged manifest (CANSCall does), which makes any mask that
                // contains it throw and leaves the service without MICROPHONE.
                Log.i(
                    "[Api34 Compatibility] Trying to start service as foreground using at least FOREGROUND_SERVICE_TYPE_PHONE_CALL",
                )
                var computeMask = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                if (PermissionHelper.singletonHolder().get().hasCameraPermission()) {
                    Log.i(
                        "[Api34 Compatibility] CAMERA permission has been granted, adding FOREGROUND_SERVICE_TYPE_CAMERA",
                    )
                    computeMask = computeMask or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                }
                if (PermissionHelper.singletonHolder().get().hasRecordAudioPermission()) {
                    Log.i(
                        "[Api34 Compatibility] RECORD_AUDIO permission has been granted, adding FOREGROUND_SERVICE_TYPE_MICROPHONE",
                    )
                    computeMask = computeMask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                computeMask
            } else {
                Log.i(
                    "[Api34 Compatibility] Trying to start service as foreground using only FOREGROUND_SERVICE_TYPE_DATA_SYNC because no call at the time",
                )
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }

            try {
                service.startForeground(
                    notifId,
                    notif,
                    mask,
                )
            } catch (fssnae: ForegroundServiceStartNotAllowedException) {
                Log.e("[Api34 Compatibility] Can't start service as foreground! $fssnae")
            } catch (se: SecurityException) {
                Log.e("[Api34 Compatibility] Can't start service as foreground! $se")
            } catch (e: Exception) {
                Log.e("[Api34 Compatibility] Can't start service as foreground! $e")
            }
        }
    }
}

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

        /**
         * Types active calls (masks: [CallForegroundTypes]) so foreground exit
         * doesn't silence audio ("App op 27 missing"). Reposts [notif] under [notifId].
         *
         * Skips if already holding all types (unless [force]). Safe against refusal.
         * @return true if it now holds all possible call types.
         */
        fun startActiveCallForegroundService(
            service: Service,
            notifId: Int,
            notif: Notification,
            ringingOnly: Boolean,
            isVideoCall: Boolean,
            force: Boolean,
        ): Boolean {
            val permissions = PermissionHelper.singletonHolder().get()
            val hasRecordAudio = permissions.hasRecordAudioPermission()
            val hasCamera = permissions.hasCameraPermission()
            val held = service.foregroundServiceType
            if (!force && !CallForegroundTypes.needsRetype(held, ringingOnly, isVideoCall, hasRecordAudio, hasCamera)) {
                return true
            }
            if (!ringingOnly && !hasRecordAudio) {
                Log.w("[Api34 Compatibility] RECORD_AUDIO not granted, call service can't hold FOREGROUND_SERVICE_TYPE_MICROPHONE")
            }
            val attempts = CallForegroundTypes.attempts(held, ringingOnly, isVideoCall, hasRecordAudio, hasCamera)
            Log.i(
                "[Api34 Compatibility] Typing call service (ringingOnly=[$ringingOnly], video=[$isVideoCall]), held [${
                    CallForegroundTypes.hex(
                        held
                    )
                }], attempts ${attempts.map { CallForegroundTypes.hex(it) }}",
            )
            for (mask in attempts) {
                if (tryStartForeground(service, notifId, notif, mask)) break
            }
            return !CallForegroundTypes.needsRetype(
                service.foregroundServiceType,
                ringingOnly,
                isVideoCall,
                hasRecordAudio,
                hasCamera,
            )
        }

        /**
         * Drops MICROPHONE/CAMERA after the last call by re-typing to PHONE_CALL
         * (manifest default) and reposting [notif].
         *
         * @return false if nothing to drop or refused (types are preserved).
         */
        fun releaseCallForegroundTypes(service: Service, notifId: Int, notif: Notification): Boolean {
            if (!CallForegroundTypes.holdsCallOnlyTypes(service.foregroundServiceType)) return false
            return tryStartForeground(service, notifId, notif, CallForegroundTypes.PHONE_CALL)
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
                    "[Api34 Compatibility] Call service foreground types requested [${CallForegroundTypes.hex(mask)}], now [${
                        CallForegroundTypes.hex(
                            service.foregroundServiceType
                        )
                    }]",
                )
                true
            } catch (e: Exception) {
                // ForegroundServiceStartNotAllowedException, SecurityException (while-in-use type
                // refused, missing permission), IllegalArgumentException (type not in the manifest).
                Log.e(
                    "[Api34 Compatibility] Can't type call service [${CallForegroundTypes.hex(mask)}], still [${
                        CallForegroundTypes.hex(
                            service.foregroundServiceType
                        )
                    }]! $e",
                )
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

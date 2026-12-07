/*
 * Copyright (C) 2025 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.screenrecord

import android.Manifest
import android.app.ActivityManager
import android.app.Dialog
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.UserHandle
import android.util.Log
import com.android.systemui.screenrecord.data.repository.ScreenRecordingServiceRepository
import com.android.systemui.screenrecord.data.repository.ScreenRecordingStartStopRepository
import com.android.systemui.settings.UserTracker
import dagger.Lazy

internal class AthensScreenRecordingPrompt(
    private val context: Context,
    private val userTracker: UserTracker,
    private val screenRecordUxController: Lazy<ScreenRecordUxController>,
    private val startStopRepository: Lazy<ScreenRecordingStartStopRepository>,
) {
    private var sidebarPrompt: Dialog? = null
    private val sidebarUserCallback =
        object : UserTracker.Callback {
            override fun onUserChanging(newUser: Int, userContext: Context) {
                sidebarPrompt?.dismiss()
            }
        }

    private val sidebarReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(receivingContext: Context, intent: Intent) {
                if (intent.action != ACTION_ATHENS_SCREEN_RECORD_PROMPT ||
                    intent.`package` != context.packageName || isInitialStickyBroadcast ||
                    !isTrustedSidebarCaller(sentFromUid, sentFromPackage)
                ) {
                    return
                }
                showSidebarPrompt()
            }
        }

    fun start() {
        if (Build.DEVICE != "athens") return
        context.registerReceiverAsUser(
            sidebarReceiver,
            UserHandle.ALL,
            IntentFilter(ACTION_ATHENS_SCREEN_RECORD_PROMPT),
            Manifest.permission.WRITE_SECURE_SETTINGS,
            null,
            Context.RECEIVER_EXPORTED,
        )
        userTracker.addCallback(sidebarUserCallback, context.mainExecutor)
    }

    private fun isTrustedSidebarCaller(uid: Int, sender: String?): Boolean {
        if (uid < 0 || sender != SECURITY_CENTER || UserHandle.getAppId(uid) != Process.SYSTEM_UID) {
            return false
        }
        val userId = UserHandle.getUserId(uid)
        if (userId != userTracker.userId || userId != ActivityManager.getCurrentUser() ||
            userTracker.isUserSwitching
        ) {
            return false
        }
        val packageManager = context.packageManager
        return try {
            packageManager.getPackageUidAsUser(SECURITY_CENTER, userId) == uid &&
                packageManager.checkSignatures("android", SECURITY_CENTER) ==
                    PackageManager.SIGNATURE_MATCH
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    private fun showSidebarPrompt() {
        if (context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false ||
            context.getSystemService(PowerManager::class.java)?.isInteractive != true ||
            sidebarPrompt?.isShowing == true
        ) {
            return
        }
        val controller = screenRecordUxController.get()
        if (controller !is ScreenRecordLegacyUxControllerImpl ||
            controller.isStarting || controller.isRecording
        ) {
            return
        }
        try {
            val repository = startStopRepository.get()
            if (repository is ScreenRecordingServiceRepository && repository.status.value.isRecording) {
                return
            }
            // SystemUI owns the original confirmation. Its Start button owns countdown and capture.
            sidebarPrompt = controller.createScreenRecordDialog(null).also { it.show() }
            Log.d(TAG, "Displayed the SystemUI screen recording prompt")
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not show the SystemUI screen recording prompt", e)
        }
    }

    private companion object {
        const val TAG = "AthensScreenRecord"
        const val SECURITY_CENTER = "com.miui.securitycenter"
        const val ACTION_ATHENS_SCREEN_RECORD_PROMPT =
            "org.infinityx.athens.action.SCREEN_RECORD_PROMPT"
    }
}

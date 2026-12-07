/*
 * Copyright (C) 2020 The Android Open Source Project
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
package com.android.server.am;

import android.content.pm.ApplicationInfo;
import android.os.Process;

import com.android.server.SystemConfig;

/** Keeps the TSM stopped state when the original NFC process asks for its provider. */
final class AthensNfcProviderPolicy {
    private AthensNfcProviderPolicy() {}

    static boolean shouldKeepStopped(ActivityManagerService service, ProcessRecord caller,
            int callingUid, String callingPackage, String authority, int userId,
            boolean requireCleanupLibrary) {
        if (callingUid != Process.NFC_UID || caller == null
                || !"com.android.nfc".equals(caller.processName)
                || !"com.android.nfc".equals(callingPackage)
                || !"com.miui.tsmclient.provider".equals(authority)
                || (requireCleanupLibrary && !SystemConfig.getInstance().getSharedLibraries()
                        .containsKey("athens-stock-nfc-raw-cleanup"))) {
            return false;
        }
        final ApplicationInfo tsm = service.getPackageManagerInternal()
                .getApplicationInfo("com.miui.tsmclient", 0, Process.SYSTEM_UID, userId);
        return tsm == null || (tsm.flags & ApplicationInfo.FLAG_STOPPED) != 0;
    }
}

/*
 * Copyright (C) 2006 The Android Open Source Project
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

package android.content;

import android.Manifest;
import android.annotation.Nullable;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;

import java.util.HexFormat;

/** Dispatches authorized cleanup for the factory NFC and TSM packages. */
final class AthensTsmProviderCompat {
    private static final String TAG = "ContentProvider";

    private AthensTsmProviderCompat() {}

    static Bundle finishRawDoorCardSession(ContentProvider provider,
            @Nullable Bundle extras) {
        final Context context = provider.requireContext();
        final PackageManager pm = context.getPackageManager();
        final byte[] stockCertificate = HexFormat.of().parseHex(
                "C9009D01EBF9F5D0302BC71B2FE9AA9A47A432BBA17308A3111B75D7B2149025");
        if (Process.myUid() != Process.NFC_UID || Binder.getCallingUid() != Process.NFC_UID
                || Binder.getCallingPid() == Process.myPid()
                || !"com.miui.tsmclient".equals(context.getPackageName())
                || !"com.android.nfc".equals(provider.getCallingPackage())
                || !pm.hasSigningCertificate("com.miui.tsmclient", stockCertificate,
                        PackageManager.CERT_INPUT_SHA256)
                || !pm.hasSigningCertificate("com.android.nfc", stockCertificate,
                        PackageManager.CERT_INPUT_SHA256)) {
            throw new SecurityException("Original NFC and TSM required for raw door-card close");
        }
        context.enforceCallingPermission(Manifest.permission.WRITE_SECURE_SETTINGS,
                "WRITE_SECURE_SETTINGS required for raw door-card close");
        try {
            // Available through the stock-build Xiaomi NFC shared library only.
            return (Bundle) context.getClassLoader()
                    .loadClass("com.xiaomi.nfc.AthensTsmRecovery")
                    .getMethod("recoverFromProvider", Context.class, Bundle.class)
                    .invoke(null, context, extras);
        } catch (ReflectiveOperationException | LinkageError e) {
            Log.w(TAG, "Cannot dispatch original TSM raw door-card close", e);
            return Bundle.EMPTY;
        }
    }
}

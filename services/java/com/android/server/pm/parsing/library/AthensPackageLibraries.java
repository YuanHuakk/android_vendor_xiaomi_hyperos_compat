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

package com.android.server.pm.parsing.library;

import android.content.pm.Signature;
import android.util.PackageUtils;

import com.android.internal.pm.parsing.pkg.ParsedPackage;
import com.android.server.SystemConfig;

import java.util.List;

/** Installs the library adapters for the supplied Xiaomi system packages. */
final class AthensPackageLibraries {
    private AthensPackageLibraries() {}

    static void appendUpdaters(List<PackageSharedLibraryUpdater> packageUpdaters) {
        final var libraries = SystemConfig.getInstance().getSharedLibraries();
        if (libraries.containsKey(XiaomiAccountLibraryUpdater.LIBRARY_NAME)) {
            packageUpdaters.add(new XiaomiAccountLibraryUpdater());
        }

        if (libraries.containsKey(StockNfcLibraryUpdater.MIUI_FRAMEWORK_LIBRARY)
                || libraries.containsKey(StockNfcLibraryUpdater.CALLBACK_ABI_LIBRARY)) {
            packageUpdaters.add(new StockNfcLibraryUpdater());
        }
    }

    private static final class XiaomiAccountLibraryUpdater extends PackageSharedLibraryUpdater {
        private static final String LIBRARY_NAME = "athens-xiaomi-account-compat";

        @Override
        public void updatePackage(ParsedPackage parsedPackage, boolean isSystemApp,
                boolean isUpdatedSystemApp) {
            if (isSystemApp && "com.xiaomi.account".equals(parsedPackage.getPackageName())) {
                prefixImplicitDependency(parsedPackage, "micloud-sdk", LIBRARY_NAME);
            } else {
                removeLibrary(parsedPackage, LIBRARY_NAME);
            }
        }
    }

    private static final class StockNfcLibraryUpdater extends PackageSharedLibraryUpdater {
        private static final String MIUI_FRAMEWORK_LIBRARY = "athens-stock-nfc-miui-framework";
        private static final String CALLBACK_ABI_LIBRARY = "athens-stock-nfc-callback-abi";
        private static final String STOCK_CERT_SHA256 =
                "C9009D01EBF9F5D0302BC71B2FE9AA9A47A432BBA17308A3111B75D7B2149025";

        @Override
        public void updatePackage(ParsedPackage parsedPackage, boolean isSystemApp,
                boolean isUpdatedSystemApp) {
            if (isSystemApp && !isUpdatedSystemApp
                    && "com.android.nfc".equals(parsedPackage.getPackageName())
                    && hasStockCertificate(parsedPackage)) {
                prefixRequiredLibrary(parsedPackage, CALLBACK_ABI_LIBRARY);
                prefixRequiredLibrary(parsedPackage, MIUI_FRAMEWORK_LIBRARY);
            } else {
                removeLibrary(parsedPackage, MIUI_FRAMEWORK_LIBRARY);
                removeLibrary(parsedPackage, CALLBACK_ABI_LIBRARY);
            }
        }

        private static boolean hasStockCertificate(ParsedPackage parsedPackage) {
            final Signature[] signatures = parsedPackage.getSigningDetails().getSignatures();
            return signatures != null && signatures.length == 1
                    && STOCK_CERT_SHA256.equals(
                            PackageUtils.computeSha256Digest(signatures[0].toByteArray()));
        }
    }
}

/*
 * Copyright (C) 2026 The Android Open Source Project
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
package com.android.server.app;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.util.Slog;

/** Reads the built-in GameSpace game list for foreground groups outside the stock list. */
final class AthensStockGameSelection {
    private static final String TAG = "AthensGameSelection";
    private static final String GAME_LIST = "gamespace_game_list";

    private final Context mContext;

    AthensStockGameSelection(Context context) {
        mContext = context;
    }

    boolean isSelected(String packageName, int userId, int callerUid) {
        try {
            final String list = Settings.System.getStringForUser(
                    mContext.getContentResolver(), GAME_LIST, userId);
            if (list != null) {
                for (String entry : list.split(";")) {
                    if (entry.isEmpty()) continue;
                    final int separator = entry.indexOf('=');
                    final String name = separator < 0 ? entry : entry.substring(0, separator);
                    if (packageName.equals(name)) return true;
                }
            }
            final ApplicationInfo app = mContext.getPackageManager().getApplicationInfoAsUser(
                    packageName, PackageManager.MATCH_ALL, userId);
            return app.category == ApplicationInfo.CATEGORY_GAME
                    || (app.flags & ApplicationInfo.FLAG_IS_GAME) != 0;
        } catch (PackageManager.NameNotFoundException | RuntimeException failure) {
            Slog.w(TAG, "Cannot read the GameSpace selection for " + packageName, failure);
            return false;
        }
    }
}

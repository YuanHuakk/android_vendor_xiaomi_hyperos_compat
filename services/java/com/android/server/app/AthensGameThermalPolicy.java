/*
 * Copyright (C) 2026 The Android Open Source Project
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
package com.android.server.app;

import android.annotation.Nullable;
import android.os.Environment;
import android.util.Slog;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/** Reads the PowerKeeper foreground groups generated from the matching stock firmware. */
final class AthensGameThermalPolicy {
    private static final String TAG = "AthensGameThermal";
    private static final int OPTIMIZED_GAME_GROUP = 16;
    private final Map<String, Integer> mGroups;

    private AthensGameThermalPolicy(Map<String, Integer> groups) {
        mGroups = Map.copyOf(groups);
    }

    @Nullable
    static AthensGameThermalPolicy load() {
        final Path path = Environment.getProductDirectory().toPath()
                .resolve("etc/athens_thermal_groups_406.json");
        try {
            return parse(Files.readString(path));
        } catch (IOException | JSONException | RuntimeException failure) {
            Slog.w(TAG, "Cannot load the stock thermal foreground groups", failure);
            return null;
        }
    }

    static AthensGameThermalPolicy parse(String text) throws JSONException {
        final JSONObject policy = new JSONObject(text);
        final String variant = policy.getString("firmware_variant");
        if (policy.getInt("schema_version") != 1
                || (!"CN".equals(variant) && !"international".equals(variant))) {
            throw new JSONException("Unsupported stock thermal policy");
        }
        final JSONObject groups = policy.getJSONObject("foreground_groups");
        final Map<String, Integer> resolved = new HashMap<>();
        for (Iterator<String> keys = groups.keys(); keys.hasNext(); ) {
            final String pkg = keys.next();
            final int group = groups.getInt(pkg);
            if (pkg.isEmpty() || !pkg.equals(pkg.trim()) || group < 1 || group > 21) {
                throw new JSONException("Invalid stock thermal foreground group");
            }
            resolved.put(pkg, group);
        }
        if (resolved.isEmpty()) throw new JSONException("Empty stock thermal foreground groups");
        return new AthensGameThermalPolicy(resolved);
    }

    boolean matchesPerformanceScene(String pkg, int scene) {
        return scene > 0 && scene == performanceScene(pkg);
    }

    boolean isStockPackage(String pkg) {
        return mGroups.containsKey(pkg);
    }

    /**
     * The caller must verify that unlisted packages belong to the selected game list.
     * Explicit stock non-game groups never fall back to the user-added game profile.
     */
    int performanceScene(String pkg) {
        return switch (mGroups.getOrDefault(pkg, OPTIMIZED_GAME_GROUP)) {
            case 3, 10, OPTIMIZED_GAME_GROUP -> 18;
            case 6 -> 25;
            case 12 -> 20;
            default -> 0;
        };
    }
}

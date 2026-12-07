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

package com.android.server.audio;

import android.util.Slog;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** Stock Athens speaker volume tuning and app-specific Dolby profiles. */
final class AthensBoseTuning {
    private static final String TAG = "AthensBoseTuning";
    private static final Path CONFIG_PATH = Path.of("/odm/etc/audio/audio_effects_config.json");
    private static final int MAX_CONFIG_BYTES = 64 * 1024;
    private static final int MAX_NORMALIZED_VOLUME = 150;
    private static final int DEFAULT_DOLBY_PROFILE = 0;
    // The Athens dax-default.xml defines profiles 0 through 6.
    private static final int MAX_DOLBY_PROFILE = 6;
    private static final AthensBoseTuning EMPTY =
            new AthensBoseTuning(List.of(), Map.of(), false, false);

    private final List<VolumeBand> mDolbyVolumeBands;
    private final Map<String, Integer> mDolbyProfiles;
    private final boolean mDolbyAppProfiles;
    private final boolean mMiSoundVolume;

    private AthensBoseTuning(List<VolumeBand> dolbyVolumeBands,
            Map<String, Integer> dolbyProfiles, boolean dolbyAppProfiles, boolean miSoundVolume) {
        mDolbyVolumeBands = List.copyOf(dolbyVolumeBands);
        mDolbyProfiles = Map.copyOf(dolbyProfiles);
        mDolbyAppProfiles = dolbyAppProfiles;
        mMiSoundVolume = miSoundVolume;
    }

    static AthensBoseTuning load() {
        try (InputStream input = Files.newInputStream(CONFIG_PATH)) {
            byte[] data = input.readNBytes(MAX_CONFIG_BYTES + 1);
            if (data.length > MAX_CONFIG_BYTES) {
                throw new IOException("Audio tuning configuration is too large");
            }
            JSONObject config = new JSONObject(new String(data, StandardCharsets.UTF_8));
            JSONObject flags = config.getJSONObject("scenario_volume_flag");
            boolean dolbyAppProfiles = flags.getBoolean("dolby_multiscenario");
            return new AthensBoseTuning(
                    flags.getBoolean("dolby_multilevel_volume")
                            ? readVolumeBands(config.getJSONArray("volume_levels")) : List.of(),
                    dolbyAppProfiles
                            ? readDolbyProfiles(config.getJSONObject("app_profiles")) : Map.of(),
                    dolbyAppProfiles, flags.getBoolean("mi_multilevel_volume"));
        } catch (IOException | JSONException e) {
            Slog.w(TAG, "Unable to load stock speaker tuning", e);
            return EMPTY;
        }
    }

    String getDolbyTuningDevice(int normalizedIndex) {
        for (VolumeBand band : mDolbyVolumeBands) {
            if (band.start() <= normalizedIndex && normalizedIndex <= band.end()) {
                return band.device();
            }
        }
        return null;
    }

    int getDolbyProfile(String foregroundPackage) {
        if (foregroundPackage == null) {
            return DEFAULT_DOLBY_PROFILE;
        }
        return mDolbyProfiles.getOrDefault(foregroundPackage, DEFAULT_DOLBY_PROFILE);
    }

    boolean usesDolbyAppProfiles() {
        return mDolbyAppProfiles;
    }

    boolean usesMiSoundVolume() {
        return mMiSoundVolume;
    }

    private static List<VolumeBand> readVolumeBands(JSONArray levels) throws JSONException {
        List<VolumeBand> bands = new ArrayList<>();
        int previousEnd = -1;
        for (int i = 0; i < levels.length(); i++) {
            JSONObject level = levels.getJSONObject(i);
            JSONArray range = level.getJSONArray("range");
            int start = range.getInt(0);
            int end = range.getInt(1);
            String device = level.getString("device_id");
            if (range.length() != 2 || start <= previousEnd || start > end
                    || end > MAX_NORMALIZED_VOLUME || device.isBlank()) {
                throw new JSONException("Invalid speaker volume band at index " + i);
            }
            bands.add(new VolumeBand(start, end, device));
            previousEnd = end;
        }
        return bands;
    }

    private static Map<String, Integer> readDolbyProfiles(JSONObject profiles) throws JSONException {
        Map<String, Integer> packagesToProfiles = new HashMap<>();
        for (Iterator<String> names = profiles.keys(); names.hasNext(); ) {
            String name = names.next();
            JSONObject entry = profiles.getJSONObject(name);
            int profile = entry.getInt("dolby_profile");
            if (profile <= DEFAULT_DOLBY_PROFILE || profile > MAX_DOLBY_PROFILE) {
                throw new JSONException("Invalid Dolby profile for " + name);
            }
            JSONArray packages = entry.getJSONArray("packages");
            for (int i = 0; i < packages.length(); i++) {
                String packageName = packages.getString(i);
                Integer previous = packagesToProfiles.putIfAbsent(packageName, profile);
                if (packageName.isBlank() || (previous != null && previous != profile)) {
                    throw new JSONException("Invalid or conflicting Dolby package in " + name);
                }
            }
        }
        return packagesToProfiles;
    }

    private record VolumeBand(int start, int end, String device) {}
}

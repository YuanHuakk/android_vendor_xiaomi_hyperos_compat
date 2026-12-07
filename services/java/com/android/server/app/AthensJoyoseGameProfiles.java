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

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** Selects display-only Novatek local-game profiles from the Athens 406 defaults. */
final class AthensJoyoseGameProfiles {
    static final int MODE_OFF = 0;
    static final int MODE_FI = 1;
    static final int MODE_SR = 2;
    static final int MODE_FISR = 4;
    static final int SR_DEFAULT_REFRESH_RATE = 60;

    private static final int MAX_FILE_BYTES = 64 * 1024;
    private static final float MIN_HELD_60_FPS = 54f;
    private static final float MAX_HELD_60_FPS = 66f;
    // At half of 185 Hz, 31 source intervals in FrameTimeline's 64-display-frame history
    // normally span 62 display periods. Allow one short period at entry and up to two
    // periods of error in either direction for a briefly departing selected profile.
    private static final float MIN_ENTRY_93_FPS = 91.5f;
    private static final float MAX_ENTRY_93_FPS = 185f * 31 / (2 * 31 - 1);
    private static final float MIN_HELD_93_FPS = 185f * 31 / (2 * 31 + 2);
    private static final float MAX_HELD_93_FPS = 185f * 31 / (2 * 31 - 2);
    private static final String STOCK_SOURCE_HASH =
            "25504dc938adb25cfdc20b9144957d53e727f2bd74dde03daea299ce6723818e";
    private static final Pattern PACKAGE =
            Pattern.compile("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+");
    private static final Pattern INTEGER = Pattern.compile("[0-9]{1,3}");
    private static final Pattern DECIMAL = Pattern.compile("[0-9]{1,3}(?:\\.[0-9]{1,2})?");
    private static final Pattern PARAMETER = Pattern.compile("(?:[0-9]{1,3}|0x[0-9a-f]{1,4})");
    // Positional fields in the original Joyose Novatek command, starting after Category:0.
    private static final String[] PARAMETER_NAMES = {"InputFPS", "TargetFPS", "MEMC", "MEMCMode",
            "LDSR", "LDSRMode", "SDR2HDR", "SDR2HDRMode", "Sharpness", "SharpnessMode",
            "3DLUT", "3DLUTMode", "LDSRV2Mode", "GEX", "GEXMode", "EMV", "EMVMode"};

    record Selection(String packageName, int strategy, int inputFps, int targetRefreshRate,
            String command) {
        boolean isTolerableFpsDeparture(float observedFps) {
            if (strategy != MODE_FI && strategy != MODE_FISR) return false;
            if (inputFps == 60 && targetRefreshRate == 120) {
                return is60FpsDeparture(observedFps);
            }
            return is93To185(inputFps, targetRefreshRate)
                    && ((observedFps >= MIN_HELD_93_FPS && observedFps < MIN_ENTRY_93_FPS)
                            || (observedFps > MAX_ENTRY_93_FPS && observedFps <= MAX_HELD_93_FPS));
        }
    }

    private record ThermalThresholds(float stop, float recovery) {}

    private record Rule(int mode, float dynamicFps, int inputFps, int refreshRate, boolean nonPlaying,
            ThermalThresholds tgame, ThermalThresholds mgame, List<String> fields) {}

    private final Map<String, List<Rule>> mProfiles;
    private final Map<String, Integer> mGexLimits;
    private final Map<String, Integer> mStrategyModes;
    private final String mMiVkProfile;

    static AthensJoyoseGameProfiles load(InputStream stream) throws IOException, JSONException {
        final byte[] bytes = stream.readNBytes(MAX_FILE_BYTES + 1);
        if (bytes.length > MAX_FILE_BYTES) throw new IOException("Game profile file is too large");
        final JSONObject config = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        if (!"406".equals(config.getString("stock_firmware"))
                || !STOCK_SOURCE_HASH.equals(config.getString("stock_asset_sha256"))
                || !"booster_config".equals(config.getString("config_name"))) {
            throw new JSONException("Unexpected Athens game profile source");
        }
        final Set<String> denied = readDenylist(config.getJSONArray("novatek_black_app"));
        final JSONObject extras = config.getJSONObject("novatek_extend_config");
        final Map<String, List<Rule>> profiles = new HashMap<>();
        readProfiles(config.getJSONArray("novatek_game_params"), profiles, false, denied);
        readProfiles(extras.getJSONArray("novatek_non_playing_config"), profiles, true, denied);
        final JSONObject mivk = config.optJSONObject("mivk_query");
        final JSONObject game = mivk == null ? null : mivk.optJSONObject(AthensEmvSession.GAME);
        return new AthensJoyoseGameProfiles(profiles,
                readGexLimits(extras.getJSONArray("novatek_gex_fps_limit")),
                readStrategyModes(config.getJSONObject("fisr_config").getJSONArray("enhance_config")),
                game == null ? null : game.toString());
    }

    private AthensJoyoseGameProfiles(Map<String, List<Rule>> profiles,
            Map<String, Integer> gexLimits, Map<String, Integer> strategyModes, String miVkProfile) {
        mProfiles = profiles;
        mGexLimits = gexLimits;
        mStrategyModes = strategyModes;
        mMiVkProfile = miVkProfile;
    }

    String getMiVkProfile() {
        return mMiVkProfile;
    }

    boolean supportsPackage(String pkg, int mode) {
        if (mode != MODE_FI && mode != MODE_SR && mode != MODE_FISR) return false;
        final List<Rule> rules = mProfiles.get(pkg);
        if (rules == null || (mode != MODE_SR
                && (mStrategyModes.getOrDefault(pkg, mStrategyModes.getOrDefault("OTHER", 0))
                & mode) == 0)) {
            return false;
        }
        for (Rule rule : rules) {
            if (rule.mode() == mode && !rule.nonPlaying()) return true;
        }
        return false;
    }

    boolean hasTargetRefreshRate(String pkg, int mode, int targetHz) {
        if (!supportsPackage(pkg, mode)) return false;
        for (Rule rule : mProfiles.get(pkg)) {
            if (rule.mode() == mode && rule.refreshRate() == targetHz && !rule.nonPlaying()) {
                return true;
            }
        }
        return false;
    }

    Selection select(String pkg, int mode, float inputFps, int physicalRefreshRate,
            float temperatureC, boolean tgame, Selection previous) {
        return select(pkg, mode, inputFps, physicalRefreshRate, temperatureC, tgame, previous,
                false);
    }

    Selection select(String pkg, int mode, float inputFps, int physicalRefreshRate,
            float temperatureC, boolean tgame, Selection previous, boolean allowBriefDeparture) {
        if (!supportsPackage(pkg, mode) || !Float.isFinite(temperatureC) || temperatureC <= 0) {
            return null;
        }
        final boolean hasInputFps = Float.isFinite(inputFps) && inputFps > 0;
        Rule selected = null;
        for (Rule rule : mProfiles.get(pkg)) {
            if (rule.mode() != mode || rule.refreshRate() != physicalRefreshRate) continue;
            if (mode != MODE_SR) {
                // Stock asks its game policy for ceil(dynamicFps) - 1. Require a matching live
                // rate between that request and the command's configured input to use it here.
                final int requestedFps = (int) Math.ceil(rule.dynamicFps()) - 1;
                final float maxEntryFps = Math.max(rule.dynamicFps(),
                        is93To185(rule.inputFps(), rule.refreshRate())
                                ? MAX_ENTRY_93_FPS : rule.inputFps());
                // The stock 60-to-120 profile tolerates a wider live rate band than the
                // exact command input. Keep the same band before and after selection.
                final boolean within60Hold = rule.inputFps() == 60
                        && rule.refreshRate() == 120
                        && inputFps >= MIN_HELD_60_FPS && inputFps <= MAX_HELD_60_FPS;
                if (!hasInputFps
                        || ((Math.round(inputFps) < requestedFps || inputFps > maxEntryFps)
                                && !within60Hold
                                && !canHoldFpsProfile(pkg, rule, inputFps, previous,
                                        allowBriefDeparture))) {
                    continue;
                }
            }
            // The stock override is keyed by a gameplay-scene signal, not the measured rate alone.
            if (rule.nonPlaying()) return null;
            // The active timing must identify one command.
            if (selected != null) return null;
            selected = rule;
        }
        if (selected == null) return null;
        // Standalone SR uses the default physical rate without changing panel mode. The
        // stock per-package effective FPS limit applies only to this strategy.
        final Integer gexLimit = mGexLimits.get(pkg);
        final boolean omitGex = mode == MODE_SR && gexLimit != null
                && physicalRefreshRate > gexLimit && (!hasInputFps || inputFps > gexLimit);
        final Selection candidate = new Selection(pkg, mode, selected.inputFps(),
                selected.refreshRate(), commandFor(selected, omitGex));
        final ThermalThresholds thresholds = tgame ? selected.tgame() : selected.mgame();
        final boolean tooWarm = candidate.equals(previous) ? temperatureC >= thresholds.stop()
                : temperatureC > thresholds.recovery();
        return tooWarm ? null : candidate;
    }

    private static boolean is60FpsDeparture(float inputFps) {
        // For 60-to-120 the nominal input interval is two display refresh periods.
        return (inputFps < MIN_HELD_60_FPS || inputFps > MAX_HELD_60_FPS)
                && Math.round(120f / inputFps) == 2;
    }

    private static boolean is93To185(int inputFps, int targetRefreshRate) {
        return inputFps == 93 && targetRefreshRate == 185;
    }

    private static boolean canHoldFpsProfile(String pkg, Rule rule, float inputFps,
            Selection previous, boolean allowBriefDeparture) {
        // Presented-frame counts fluctuate over a short window even at the same cadence.
        // Only the already selected command can use its temporary tolerance.
        return allowBriefDeparture && previous != null
                && previous.isTolerableFpsDeparture(inputFps)
                && previous.equals(new Selection(pkg, rule.mode(), rule.inputFps(),
                        rule.refreshRate(), commandFor(rule, false)));
    }

    private static String commandFor(Rule rule, boolean omitGex) {
        return commandFor(rule.fields(), omitGex);
    }

    private static String commandFor(List<String> fields, boolean omitGex) {
        final StringJoiner command = new StringJoiner(",");
        command.add("Category:0");
        for (int index = 0; index < fields.size(); index++) {
            if (omitGex && (index == 13 || index == 14)) continue;
            command.add(PARAMETER_NAMES[index] + ":" + fields.get(index));
        }
        return command.toString();
    }

    static String externalMotionVectorCommand(String pkg) {
        final String command = stockEmvCommand(pkg);
        return command == null ? null : commandFor(List.of(command.split(",")), false);
    }

    private static void readProfiles(JSONArray rows, Map<String, List<Rule>> profiles,
            boolean nonPlaying, Set<String> denied) throws JSONException {
        final Set<String> packages = new HashSet<>();
        for (int index = 0; index < rows.length(); index++) {
            final String[] parts = rows.getString(index).split("_", -1);
            if (parts.length != (nonPlaying ? 3 : 4) || !packages.add(parts[0])) {
                throw new JSONException("Invalid or duplicate Novatek game row");
            }
            final String pkg = parts[0];
            if (!nonPlaying && "OTHERS".equals(pkg)) continue;
            if (!PACKAGE.matcher(pkg).matches()) throw new JSONException("Invalid package name");
            if (denied.contains(pkg) || (nonPlaying && !profiles.containsKey(pkg))) continue;
            final List<Rule> rules = profiles.computeIfAbsent(pkg, ignored -> new ArrayList<>());
            if (!nonPlaying) appendRules(pkg, parts[2], MODE_SR, false, rules);
            // Read the same package's input-image calibration before its standalone FI row.
            appendRules(pkg, parts[nonPlaying ? 2 : 3], MODE_FISR, nonPlaying, rules);
            appendRules(pkg, parts[1], MODE_FI, nonPlaying, rules);
        }
    }

    private static void appendRules(String pkg, String variants, int mode, boolean nonPlaying,
            List<Rule> rules) throws JSONException {
        for (String variant : variants.split("\\|", -1)) {
            final String[] row = variant.split("#", -1);
            if (row.length != 7) throw new JSONException("Invalid Novatek profile shape");
            final String[] fields = row[2].split(",", -1);
            if (fields.length != 4 && fields.length != 8 && fields.length != 13
                    && fields.length != 15 && fields.length != 17) {
                throw new JSONException("Invalid Novatek display command shape");
            }
            for (String field : fields) {
                if (!PARAMETER.matcher(field).matches()) {
                    throw new JSONException("Invalid Novatek display parameter");
                }
            }
            if (fields.length == 17 && (mode != MODE_FI || nonPlaying
                    || !row[2].equals(stockEmvCommand(pkg)))) continue;
            final float dynamicFps = readDecimal(row[0]);
            final int targetFps = readInteger(row[1]);
            final int inputFps = readInteger(fields[0]);
            final int commandTargetFps = readInteger(fields[1]);
            final boolean fi = "1".equals(fields[2]);
            final boolean sr = fields.length > 4 && "1".equals(fields[4]);
            if ((mode != MODE_SR) != fi || (mode != MODE_FI) != sr
                    || targetFps != commandTargetFps
                    || (!fi && (targetFps != 0 || inputFps != 0 || dynamicFps != 0))
                    || (fi && (inputFps <= 0 || targetFps <= inputFps || dynamicFps <= 0))) {
                throw new JSONException("Inconsistent Novatek display rule");
            }
            for (int index : new int[] {2, 4, 6, 8, 10, 13}) {
                if (fields.length > index && !"0".equals(fields[index])
                        && !"1".equals(fields[index])) {
                    throw new JSONException("Invalid Novatek display feature switch");
                }
            }
            final float tgameStop = readDecimal(row[3]);
            final float tgameRecovery = readDecimal(row[4]);
            final float mgameStop = readDecimal(row[5]);
            final float mgameRecovery = readDecimal(row[6]);
            if (tgameRecovery >= tgameStop || mgameRecovery >= mgameStop
                    || tgameStop > 100 || mgameStop > 100) {
                throw new JSONException("Invalid Novatek temperature hysteresis");
            }
            final var tgame = new ThermalThresholds(tgameStop, tgameRecovery);
            final var mgame = new ThermalThresholds(mgameStop, mgameRecovery);
            List<String> parameters = List.of(fields);
            if (fields.length == 17) {
                // Stock 406 starts with General when EMV and GEX are absent. Its HAL applies
                // MEMCMode and both frame rates independently of the LDSR and MV blocks.
                // Use the ordinary four-field MEMC command only if this game's own non-EMV
                // calibration uses those exact parameters under the same operating conditions.
                final List<String> memc = parameters.subList(0, 4);
                if (rules.stream().noneMatch(rule -> rule.mode() == MODE_FISR && !rule.nonPlaying()
                        && rule.fields().size() <= 15 && rule.fields().subList(0, 4).equals(memc)
                        && rule.dynamicFps() == dynamicFps && rule.refreshRate() == targetFps
                        && rule.tgame().equals(tgame) && rule.mgame().equals(mgame))) continue;
                parameters = memc;
            }
            rules.add(new Rule(mode, dynamicFps, inputFps,
                    mode == MODE_SR ? SR_DEFAULT_REFRESH_RATE : targetFps, nonPlaying,
                    tgame, mgame, parameters));
        }
    }

    // These are the six 406 package/command pairs whose image-only MEMC setup was verified
    // in the stock display service. Other external-motion-vector templates need their producer.
    static String stockEmvCommand(String pkg) {
        return switch (pkg) {
            case "com.miHoYo.Yuanshen", "com.miHoYo.yuanshencb", "com.miHoYo.ys.mi",
                    "com.miHoYo.ys.bilibili" ->
                    "60,120,1,0x2114,0,0,0,0,0,0,0,0,0,0,0,1,0x1";
            case "com.miHoYo.hkrpg", "com.miHoYo.hkrpg.bilibili" ->
                    "60,120,1,0x2214,0,0,0,0,0,0,0,0,0,0,0,1,0x2";
            default -> null;
        };
    }

    private static Set<String> readDenylist(JSONArray entries) throws JSONException {
        final Set<String> packages = new HashSet<>();
        for (int index = 0; index < entries.length(); index++) {
            final String pkg = entries.getString(index);
            if (!PACKAGE.matcher(pkg).matches() || !packages.add(pkg)) {
                throw new JSONException("Invalid or duplicate Novatek denylist package");
            }
        }
        return packages;
    }

    private static Map<String, Integer> readGexLimits(JSONArray entries) throws JSONException {
        final Map<String, Integer> limits = new HashMap<>();
        for (int index = 0; index < entries.length(); index++) {
            final String[] entry = entries.getString(index).split(":", -1);
            if (entry.length != 2 || !PACKAGE.matcher(entry[0]).matches()) {
                throw new JSONException("Invalid Novatek GEX limit");
            }
            final int limit = readInteger(entry[1]);
            if (limit <= 0 || limits.putIfAbsent(entry[0], limit) != null) {
                throw new JSONException("Invalid or duplicate Novatek GEX limit");
            }
        }
        return limits;
    }

    private static Map<String, Integer> readStrategyModes(JSONArray groups) throws JSONException {
        final Map<String, Integer> modes = new HashMap<>();
        for (int index = 0; index < groups.length(); index++) {
            final JSONObject group = groups.getJSONObject(index);
            final JSONArray policies = group.getJSONArray("enhance_policy_config");
            int groupModes = 0;
            for (int policyIndex = 0; policyIndex < policies.length(); policyIndex++) {
                final JSONObject policy = policies.getJSONObject(policyIndex);
                final String feature = policy.getString("feature");
                final String strategy = policy.getString("strategy");
                if ("FPS_FIRST".equals(feature) && "NT#FI".equals(strategy)) groupModes |= MODE_FI;
                if ("PQ_FIRST".equals(feature) && "NT#FISR".equals(strategy)) groupModes |= MODE_FISR;
            }
            final JSONArray packages = group.getJSONArray("game_list");
            for (int packageIndex = 0; packageIndex < packages.length(); packageIndex++) {
                final String pkg = packages.getString(packageIndex);
                if (!("OTHER".equals(pkg) || PACKAGE.matcher(pkg).matches())
                        || modes.putIfAbsent(pkg, groupModes) != null) {
                    throw new JSONException("Invalid or duplicate Novatek strategy package");
                }
            }
        }
        // OTHER selects a stock strategy for an existing exact raw profile only.
        return modes;
    }

    private static int readInteger(String value) throws JSONException {
        if (!INTEGER.matcher(value).matches()) throw new JSONException("Invalid integer");
        return Integer.parseInt(value);
    }

    private static float readDecimal(String value) throws JSONException {
        if (!DECIMAL.matcher(value).matches()) throw new JSONException("Invalid decimal");
        return Float.parseFloat(value);
    }
}

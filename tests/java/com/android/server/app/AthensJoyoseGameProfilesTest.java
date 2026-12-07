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

import static com.android.server.app.AthensJoyoseGameProfiles.MODE_FI;
import static com.android.server.app.AthensJoyoseGameProfiles.MODE_FISR;
import static com.android.server.app.AthensJoyoseGameProfiles.MODE_SR;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONException;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

public class AthensJoyoseGameProfilesTest {
    private static final String PACKAGE = "com.example.Game";
    private static final String DENIED = "com.example.Denied";
    private static final String THERMAL = "#45#43#43#41";
    private static final String FI = "60.2#120#60,120,1,0x2514" + THERMAL;
    private static final String SR = "0#0#0,0,0,0,1,2,1,0x535,1,1,0,0,0x22,1,2" + THERMAL;
    private static final String FISR = "60.2#120#60,120,1,0x2514,1,2,1,0x535,1,1,0,0,0x22"
            + THERMAL;
    private static final String NON_PLAYING_FI = "41#120#40,120,1,0x2514" + THERMAL;
    private static final String NON_PLAYING_FISR =
            "41#120#40,120,1,0x2514,1,2,1,0x535,1,1,0,0,0x22" + THERMAL;
    private static final String STOCK_EMV_THERMAL = "#46.7#45#43#41";
    private static final StockEmvFamily STAR_RAIL = new StockEmvFamily("0x2214", "0x2",
            "0x44", "0x42", "0x3", List.of("com.miHoYo.hkrpg", "com.miHoYo.hkrpg.bilibili"));
    private static final StockEmvFamily GENSHIN = new StockEmvFamily("0x2114", "0x1",
            "0x55", "0x52", "0x1", List.of("com.miHoYo.Yuanshen", "com.miHoYo.yuanshencb",
                    "com.miHoYo.ys.mi", "com.miHoYo.ys.bilibili"));

    @Test
    public void selectsCalibratedPlayingRateWithoutAssumingNonPlayingScene() throws Exception {
        final AthensJoyoseGameProfiles profiles = load(Rules.withNonPlaying());
        final var playing = profiles.select(PACKAGE, MODE_FI, 59.94f, 120, 41, false, null);
        assertNotNull(playing);
        assertEquals("Category:0,InputFPS:60,TargetFPS:120,MEMC:1,MEMCMode:0x2514",
                playing.command());
        assertEquals(120, playing.targetRefreshRate());
        assertNull(profiles.select(PACKAGE, MODE_FI, 39.95f, 120, 41, false, null));
        assertEquals(playing, profiles.select(PACKAGE, MODE_FI, 60.3f, 120, 41, false, null));
        assertNull(profiles.select(PACKAGE, MODE_FI, 59.94f, 60, 41, false, null));
        assertNull(profiles.select(PACKAGE, MODE_FI, Float.NaN, 120, 41, false, null));
    }

    @Test
    public void enforcesThermalHysteresisAndExactPackageNames() throws Exception {
        final AthensJoyoseGameProfiles profiles = load(Rules.withNonPlaying());
        assertFalse(profiles.supportsPackage("com.example.game", MODE_FI));
        assertFalse(profiles.supportsPackage(DENIED, MODE_FI));
        assertFalse(profiles.supportsPackage("com.example.Unknown", MODE_FI));
        assertFalse(profiles.supportsPackage("OTHERS", MODE_FI));
        assertNull(profiles.select(PACKAGE, MODE_FI, 60, 120, Float.NaN, false, null));
        assertNull(profiles.select(PACKAGE, MODE_FI, 60, 120, 42, false, null));
        final var active = profiles.select(PACKAGE, MODE_FI, 60, 120, 41, false, null);
        assertNotNull(active);
        assertEquals(active, profiles.select(PACKAGE, MODE_FI, 60, 120, 42, false, active));
        assertNull(profiles.select(PACKAGE, MODE_FI, 60, 120, 43, false, active));

        assertEquals(active, profiles.select(PACKAGE, MODE_FI, 60, 120, 43, true, null));
        assertNull(profiles.select(PACKAGE, MODE_FI, 60, 120, 44, true, null));
        assertEquals(active, profiles.select(PACKAGE, MODE_FI, 60, 120, 44, true, active));
        assertNull(profiles.select(PACKAGE, MODE_FI, 60, 120, 45, true, active));
    }

    @Test
    public void standaloneSrUsesDefaultPanelRateAndCombinedIsExplicit() throws Exception {
        final AthensJoyoseGameProfiles profiles = load(Rules.withNonPlaying());
        final var sr = profiles.select(PACKAGE, MODE_SR, Float.NaN, 60, 40, false, null);
        assertNotNull(sr);
        assertTrue(sr.command().contains("InputFPS:0,TargetFPS:0,MEMC:0,"));
        assertTrue(sr.command().endsWith(",GEX:1,GEXMode:2"));
        assertEquals(60, sr.targetRefreshRate());
        assertNull(profiles.select(PACKAGE, MODE_SR, 60, 120, 40, false, null));
        final var combined = profiles.select(PACKAGE, MODE_FISR, 59.94f, 120, 40, false, null);
        assertNotNull(combined);
        assertTrue(combined.command().contains("MEMC:1,MEMCMode:0x2514,LDSR:1,"));
        assertNull(profiles.select(PACKAGE, MODE_FISR, Float.NaN, 60, 40, false, null));
    }

    @Test
    public void retainsCombinedGexAndMatchesStockSourceRateBand() throws Exception {
        final String fi = "93#185#93,185,1,0x2514" + THERMAL;
        final String fisr = "93#185#93,185,1,0x2514,1,2,1,0x535,1,1,0,0,0x22,1,2" + THERMAL;
        final AthensJoyoseGameProfiles profiles = load(new Rules(fi, "", false), fisr, 60);
        final var atStockRequest = profiles.select(PACKAGE, MODE_FISR, 92, 185, 40, false, null);
        assertNotNull(atStockRequest);
        assertTrue(atStockRequest.command().endsWith(",GEX:1,GEXMode:2"));
        assertEquals(atStockRequest, profiles.select(PACKAGE, MODE_FISR, 92.7f, 185, 40,
                false, null));
        assertEquals(atStockRequest, profiles.select(PACKAGE, MODE_FISR, 93, 185, 40,
                false, null));
        assertNull(profiles.select(PACKAGE, MODE_FISR, 90, 185, 40, false, null));
        assertNull(profiles.select(PACKAGE, MODE_FISR, 94.53f, 185, 40, false, null));
        assertNotNull(profiles.select(PACKAGE, MODE_FI, 93, 185, 40, false, null));

        final AthensJoyoseGameProfiles lowerSrLimit = load(new Rules(fi, "", false), fisr, 50);
        final var sr = lowerSrLimit.select(PACKAGE, MODE_SR, 60, 60, 40, false, null);
        assertNotNull(sr);
        assertFalse(sr.command().contains("GEX"));
    }

    @Test
    public void rejectsEmvAndRateAmbiguityAndDuplicateStockRows() throws Exception {
        final String emv = "60.2#120#60,120,1,0x2514,0,0,0,0,0,0,0,0,0,0,0,1,0x1" + THERMAL;
        assertFalse(load(new Rules(emv, "", false)).supportsPackage(PACKAGE, MODE_FI));
        final AthensJoyoseGameProfiles ambiguous = load(new Rules(FI, FI, false));
        assertNull(ambiguous.select(PACKAGE, MODE_FI, 60, 120, 40, false, null));
        assertThrows(JSONException.class, () -> load(new Rules(FI, "", true)));
    }

    @Test
    public void derivesStandaloneFiFromEachOfTheSixStockProfiles() throws Exception {
        final AthensJoyoseGameProfiles profiles = loadStockEmvFamilies();
        for (StockEmvFamily family : List.of(STAR_RAIL, GENSHIN)) {
            for (String pkg : family.packages()) {
                assertTrue(pkg, profiles.supportsPackage(pkg, MODE_FI));
                final var fi = profiles.select(pkg, MODE_FI, 59.94f, 120, 41, false, null);
                assertNotNull(pkg, fi);
                assertEquals(pkg, fi.packageName());
                assertEquals(MODE_FI, fi.strategy());
                assertEquals(120, fi.targetRefreshRate());
                assertEquals(pkg, "Category:0,InputFPS:60,TargetFPS:120,MEMC:1,MEMCMode:"
                        + family.memcMode(), fi.command());

                final var fisr = profiles.select(pkg, MODE_FISR, 59.94f, 120, 41, false, null);
                assertNotNull(pkg, fisr);
                assertEquals(MODE_FISR, fisr.strategy());
                assertEquals(fi.targetRefreshRate(), fisr.targetRefreshRate());
                assertTrue(pkg, fisr.command().startsWith(fi.command() + ",LDSR:1,"));
                assertTrue(pkg, fisr.command().contains(",LDSRMode:" + family.ldsrMode() + ","));
                assertTrue(pkg, fisr.command().endsWith(",GEX:1,GEXMode:" + family.gexMode()));

                final var sr = profiles.select(pkg, MODE_SR, Float.NaN, 60, 41, false, null);
                assertNotNull(pkg, sr);
                assertEquals(MODE_SR, sr.strategy());
                assertEquals(60, sr.targetRefreshRate());
                assertTrue(pkg, sr.command().startsWith(
                        "Category:0,InputFPS:0,TargetFPS:0,MEMC:0,MEMCMode:0,LDSR:1,"));
                assertTrue(pkg, sr.command().endsWith(",GEX:1,GEXMode:" + family.gexMode()));
            }
        }
    }

    @Test
    public void derivedFiRetainsStockSourceRateAndThermalHysteresis() throws Exception {
        final AthensJoyoseGameProfiles profiles = loadStockEmvFamilies();
        for (StockEmvFamily family : List.of(STAR_RAIL, GENSHIN)) {
            for (String pkg : family.packages()) {
                final var fi = profiles.select(pkg, MODE_FI, 60, 120, 41, false, null);
                assertNotNull(pkg, fi);
                assertEquals(pkg, fi, profiles.select(pkg, MODE_FI, 61, 120, 41, false, null));
                assertEquals(pkg, fi, profiles.select(pkg, MODE_FI, 59, 120, 41, false, null));
                assertEquals(pkg, fi, profiles.select(pkg, MODE_FI, 61.1f, 120, 41, false, null));
                assertNull(pkg, profiles.select(pkg, MODE_FI, 60, 144, 41, false, null));
                assertNull(pkg, profiles.select(pkg, MODE_FI, Float.NaN, 120, 41, false, null));
                assertNull(pkg, profiles.select(pkg, MODE_FI, 60, 120, Float.NaN, false, null));
                assertNull(pkg, profiles.select(pkg, MODE_FI, 60, 120, 41.1f, false, null));
                assertEquals(pkg, fi,
                        profiles.select(pkg, MODE_FI, 60, 120, 42.9f, false, fi));
                assertNull(pkg, profiles.select(pkg, MODE_FI, 60, 120, 43, false, fi));
                assertEquals(pkg, fi, profiles.select(pkg, MODE_FI, 60, 120, 45, true, null));
                assertNull(pkg, profiles.select(pkg, MODE_FI, 60, 120, 45.1f, true, null));
                assertEquals(pkg, fi, profiles.select(pkg, MODE_FI, 60, 120, 46.6f, true, fi));
                assertNull(pkg, profiles.select(pkg, MODE_FI, 60, 120, 46.7f, true, fi));
            }
        }
    }

    @Test
    public void holdsSelected60To120ProfileThroughPresentationJitter() throws Exception {
        final AthensJoyoseGameProfiles profiles = loadStockEmvFamilies();
        final String pkg = GENSHIN.packages().get(0);
        for (int mode : new int[]{MODE_FI, MODE_FISR}) {
            final var selected = profiles.select(pkg, mode, 60.49f, 120, 38, false, null);
            assertNotNull(selected);
            for (float fps : new float[]{54f, 57.52f, 61.35f, 62.56f, 63.27f, 66f}) {
                assertEquals(selected, profiles.select(pkg, mode, fps, 120, 38, false, selected));
                assertEquals(selected, profiles.select(pkg, mode, fps, 120, 38, false, null));
            }
            assertNull(profiles.select(pkg, mode, 66.01f, 120, 38, false, selected));
            assertEquals(selected,
                    profiles.select(pkg, mode, 66.5f, 120, 38, false, selected, true));
            assertEquals(selected,
                    profiles.select(pkg, mode, 73.66f, 120, 38, false, selected, true));
            assertEquals(selected,
                    profiles.select(pkg, mode, 53f, 120, 38, false, selected, true));
            assertNull(profiles.select(pkg, mode, 66.5f, 120, 38, false, null, true));
            assertNull(profiles.select(pkg, mode, 90f, 120, 38, false, selected, true));
            assertNull(profiles.select(pkg, mode, 66.5f, 120, 43, false, selected, true));
            assertNull(profiles.select(pkg, mode, 53.99f, 120, 38, false, selected));
            assertNull(profiles.select(pkg, mode, Float.NaN, 120, 38, false, selected));
            assertNull(profiles.select(pkg, mode, 62f, 185, 38, false, selected));
            assertNull(profiles.select(pkg, mode, 62f, 120, 43, false, selected));
            assertNull(profiles.select(pkg, mode, 62f, 120, Float.NaN, false, selected));
            final String otherPackage = GENSHIN.packages().get(1);
            assertNull(profiles.select(otherPackage, mode, 66.5f, 120, 38, false, selected, true));
            final int otherMode = mode == MODE_FI ? MODE_FISR : MODE_FI;
            assertNull(profiles.select(pkg, otherMode, 66.5f, 120, 38, false, selected, true));
        }
    }

    @Test
    public void brieflyHoldsSelected93To185ProfileThroughPresentationJitter() throws Exception {
        final String fi = "93#185#93,185,1,0x2012" + THERMAL;
        final String fisr = "93#185#93,185,1,0x2012,1,0x22,1,0x222,0,0,0,0,0x22,1,0x7"
                + THERMAL;
        final AthensJoyoseGameProfiles profiles = load(new Rules(fi, "", false), fisr, 60);
        for (int mode : new int[]{MODE_FI, MODE_FISR}) {
            final var selected = profiles.select(PACKAGE, mode, 92.64836f, 185, 38, false, null);
            assertNotNull(selected);
            assertTrue(selected.command().startsWith(
                    "Category:0,InputFPS:93,TargetFPS:185,MEMC:1,MEMCMode:0x2012"));
            for (float fps : new float[]{91.5f, 92.94f, 93.72183f, 93.74742f}) {
                assertFalse(selected.isTolerableFpsDeparture(fps));
                assertEquals(selected, profiles.select(PACKAGE, mode, fps, 185, 38, false, null));
            }

            for (float fps : new float[]{89.95217f, 91.49f, 94.53011f, 95.58f}) {
                assertTrue(selected.isTolerableFpsDeparture(fps));
                assertEquals(selected,
                        profiles.select(PACKAGE, mode, fps, 185, 38, false, selected, true));
                assertNull(profiles.select(PACKAGE, mode, fps, 185, 38, false, selected));
                assertNull(profiles.select(PACKAGE, mode, fps, 185, 38, false, null, true));
            }

            for (float fps : new float[]{Float.NaN, 0f, 61.73f, 89f, 95.59f, 98f, 120f}) {
                assertFalse(selected.isTolerableFpsDeparture(fps));
                assertNull(profiles.select(PACKAGE, mode, fps, 185, 38, false, selected, true));
            }
            assertNull(profiles.select(PACKAGE, mode, 94.53f, 120, 38, false, selected, true));
            assertNull(profiles.select(PACKAGE, mode, 94.53f, 185, 43, false, selected, true));
            final int otherMode = mode == MODE_FI ? MODE_FISR : MODE_FI;
            assertNull(profiles.select(PACKAGE, otherMode, 94.53f, 185, 38, false, selected, true));
        }
    }

    @Test
    public void rejectsUnknownPackagesAndUnmatchedEmvProfiles() throws Exception {
        final String pkg = STAR_RAIL.packages().get(0);
        final String unknown = pkg + ".global";
        assertFalse(loadStockEmvFamilies().supportsPackage(unknown, MODE_FI));
        assertFalse(loadStockEmvFamilies().supportsPackage("com.miHoYo.yuanshen", MODE_FI));

        final String stockRow = STAR_RAIL.row(pkg);
        final String counterpart = STAR_RAIL.fisr();
        for (String row : List.of(
                STAR_RAIL.row(unknown),
                stockRow.replace(counterpart, counterpart.replace("0x2214", "0x2114")),
                stockRow.replace(counterpart, counterpart.replace("#46.7#", "#46.6#")),
                stockRow.replace(counterpart, counterpart.replace("61#120", "62#120")),
                stockRow.replace(counterpart, counterpart.replace("61#120#60,120", "62#120#61,120")),
                stockRow.replace(counterpart, counterpart.replace("#120#60,120", "#144#60,144")),
                stockRow.replace("0x2214", "0x2414"))) {
            final String fixturePackage = row.split("_", 2)[0];
            final AthensJoyoseGameProfiles profiles = loadStockRows(new JSONArray(List.of(row)));
            assertFalse(row, profiles.supportsPackage(fixturePackage, MODE_FI));
            assertNull(row, profiles.select(fixturePackage, MODE_FI, 60, 120, 41, false, null));
            assertTrue(row, profiles.supportsPackage(fixturePackage, MODE_SR));
            assertTrue(row, profiles.supportsPackage(fixturePackage, MODE_FISR));
        }

        final String externalMvFisr =
                counterpart.replace(STOCK_EMV_THERMAL, ",1,0x2" + STOCK_EMV_THERMAL);
        final var externalMv = loadStockRows(new JSONArray(
                List.of(stockRow.replace(counterpart, externalMvFisr))));
        assertFalse(externalMv.supportsPackage(pkg, MODE_FI));
        assertFalse(externalMv.supportsPackage(pkg, MODE_FISR));
        assertTrue(externalMv.supportsPackage(pkg, MODE_SR));
        assertThrows(JSONException.class, () -> loadStockRows(new JSONArray(
                List.of(stockRow.replace(counterpart, "")))));
    }

    private record StockEmvFamily(String memcMode, String emvMode, String ldsrMode,
            String ldsrV2Mode, String gexMode, List<String> packages) {
        String fisr() {
            return "61#120#60,120,1," + memcMode + ",1," + ldsrMode + ",1,0x222,0,0,0,0,"
                    + ldsrV2Mode + ",1," + gexMode + STOCK_EMV_THERMAL;
        }

        String row(String pkg) {
            final String fi = "61#120#60,120,1," + memcMode + ",0,0,0,0,0,0,0,0,0,0,0,1,"
                    + emvMode + STOCK_EMV_THERMAL;
            final String sr = "0#0#0,0,0,0,1," + ldsrMode + ",1,0x222,0,0,0,0," + ldsrV2Mode
                    + ",1," + gexMode + STOCK_EMV_THERMAL;
            return pkg + "_" + fi + "_" + sr + "_" + fisr();
        }
    }

    private static AthensJoyoseGameProfiles loadStockEmvFamilies() throws Exception {
        final JSONArray rows = new JSONArray();
        for (StockEmvFamily family : List.of(STAR_RAIL, GENSHIN)) {
            for (String pkg : family.packages()) {
                rows.put(family.row(pkg));
            }
        }
        return loadStockRows(rows);
    }

    private static AthensJoyoseGameProfiles loadStockRows(JSONArray rows) throws Exception {
        return loadFixture(rows.toString(), "", "");
    }

    private record Rules(String fi, String nonPlayingFi, boolean duplicate) {
        static Rules withNonPlaying() {
            return new Rules(FI, NON_PLAYING_FI, false);
        }
    }

    private static AthensJoyoseGameProfiles load(Rules rules) throws Exception {
        return load(rules, FISR, 60);
    }

    private static AthensJoyoseGameProfiles load(Rules rules, String fisr, int gexLimit)
            throws Exception {
        final String raw = PACKAGE + "_" + rules.fi() + "_" + SR + "_" + fisr;
        final String extra = rules.nonPlayingFi().isEmpty() ? "" : "\"" + PACKAGE + "_"
                + rules.nonPlayingFi() + "_" + NON_PLAYING_FISR + "\"";
        final JSONArray rows = new JSONArray(List.of(raw, DENIED + "_" + FI + "_" + SR + "_" + FISR,
                "OTHERS_" + FI + "_" + SR + "_" + FISR));
        if (rules.duplicate()) rows.put(raw);
        return loadFixture(rows.toString(), extra, "\"" + PACKAGE + ":" + gexLimit + "\"");
    }

    private static AthensJoyoseGameProfiles loadFixture(String rows, String extra, String gexLimits)
            throws Exception {
        final String json = """
                {
                  "stock_firmware":"406",
                  "stock_asset_sha256":"25504dc938adb25cfdc20b9144957d53e727f2bd74dde03daea299ce6723818e",
                  "config_name":"booster_config",
                  "novatek_game_params":%s,
                  "novatek_black_app":["%s"],
                  "novatek_extend_config":{
                    "novatek_non_playing_config":[%s],
                    "novatek_gex_fps_limit":[%s]
                  },
                  "fisr_config":{"enhance_config":[{"game_list":["OTHER"],
                    "enhance_policy_config":[
                      {"feature":"PQ_FIRST","strategy":"NT#FISR"},
                      {"feature":"FPS_FIRST","strategy":"NT#FI"}
                    ]
                  }]}
                }
                """.formatted(rows, DENIED, extra, gexLimits);
        return AthensJoyoseGameProfiles.load(
                new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    }
}

/*
 * Copyright (C) 2026 The Android Open Source Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.audio;

import android.util.Slog;
import android.util.Xml;

import com.android.internal.util.XmlUtils;
import com.android.modules.utils.TypedXmlPullParser;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** The factory game-effect parameters for the Athens speaker and headset routes. */
final class AthensBoseGameTuning {
    private static final String TAG = "AthensBoseGameTuning";
    private static final Path CONFIG_PATH = Path.of("/odm/etc/audio_game_effect_items.xml");
    private static final int MAX_CONFIG_BYTES = 64 * 1024;
    private static final String ENABLE_PREFIX = "misound_fps_effect=T-";
    static final String DISABLE_COMMAND = "misound_fps_effect=F-0-0-0-0";
    private static final Pattern TUPLE_PATTERN = Pattern.compile("[0-9]{1,3}(?:-[0-9]{1,3}){3}");
    private static final AthensBoseGameTuning EMPTY = new AthensBoseGameTuning(Map.of(), Map.of());

    private final Map<String, String> mSpeakerPresets;
    private final Map<String, String> mHeadsetPresets;

    private AthensBoseGameTuning(Map<String, String> speakerPresets,
            Map<String, String> headsetPresets) {
        mSpeakerPresets = Map.copyOf(speakerPresets);
        mHeadsetPresets = Map.copyOf(headsetPresets);
    }

    static AthensBoseGameTuning load() {
        try (InputStream input = Files.newInputStream(CONFIG_PATH)) {
            final byte[] data = input.readNBytes(MAX_CONFIG_BYTES + 1);
            if (data.length > MAX_CONFIG_BYTES) {
                throw new IOException("Game tuning configuration is too large");
            }
            final TypedXmlPullParser parser = Xml.newFastPullParser();
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
            parser.setInput(new ByteArrayInputStream(data), StandardCharsets.UTF_8.name());
            int type;
            do {
                type = parser.nextToken();
                if (type == XmlPullParser.DOCDECL) {
                    throw new XmlPullParserException("Document declaration in game tuning");
                }
            } while (type != XmlPullParser.START_TAG && type != XmlPullParser.END_DOCUMENT);
            parser.require(XmlPullParser.START_TAG, null, "packages");

            final Map<String, String> speakers = new HashMap<>();
            final Map<String, String> headsets = new HashMap<>();
            final int rootDepth = parser.getDepth();
            while (XmlUtils.nextElementWithin(parser, rootDepth)) {
                if ("package".equals(parser.getName())) {
                    readPackage(parser, speakers, headsets);
                }
            }
            parser.require(XmlPullParser.END_TAG, null, "packages");
            if (parser.next() != XmlPullParser.END_DOCUMENT) {
                throw new XmlPullParserException("Unexpected data after game tuning");
            }
            return new AthensBoseGameTuning(speakers, headsets);
        } catch (IOException | XmlPullParserException e) {
            Slog.w(TAG, "Unable to load stock game tuning", e);
            return EMPTY;
        }
    }

    boolean hasPresets() {
        return !mSpeakerPresets.isEmpty() || !mHeadsetPresets.isEmpty();
    }

    String getCommand(String packageName, boolean speaker) {
        if (packageName == null) {
            return null;
        }
        return (speaker ? mSpeakerPresets : mHeadsetPresets).get(packageName);
    }

    private static void readPackage(TypedXmlPullParser parser, Map<String, String> speakers,
            Map<String, String> headsets) throws IOException, XmlPullParserException {
        final String packageName = parser.getAttributeValue(null, "name");
        if (packageName == null || packageName.isBlank()) {
            throw new XmlPullParserException("Missing game package name");
        }
        final int packageDepth = parser.getDepth();
        while (XmlUtils.nextElementWithin(parser, packageDepth)) {
            if (!"device".equals(parser.getName())) {
                continue;
            }
            final String device = parser.getAttributeValue(null, "name");
            final Map<String, String> presets = "speaker".equals(device) ? speakers
                    : "headset".equals(device) ? headsets : null;
            if (presets != null) {
                final String tuple = parser.getAttributeValue(null, "param");
                if (!isValidTuple(tuple)
                        || presets.putIfAbsent(packageName, ENABLE_PREFIX + tuple) != null) {
                    throw new XmlPullParserException("Invalid or duplicate game tuning for "
                            + packageName);
                }
            }
        }
    }

    private static boolean isValidTuple(String tuple) {
        if (tuple == null || !TUPLE_PATTERN.matcher(tuple).matches()) {
            return false;
        }
        for (String part : tuple.split("-")) {
            if (Integer.parseInt(part) > 100) {
                return false;
            }
        }
        return true;
    }
}

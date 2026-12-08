/*
 * Copyright (C) 2026 The Android Open Source Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.audio;

import android.media.audiofx.AudioEffect;
import android.os.ServiceSpecificException;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Encodes the Dolby DAX and MiSound parameters used by the Athens firmware. */
final class AthensBoseEffect {
    static final UUID DOLBY = UUID.fromString("9d4921da-8225-4f29-aefa-39537a04bcaa");
    static final UUID MISOUND = UUID.fromString("5b8e36a5-144a-4c38-b1d7-0002a5d5c51b");
    static final int BAND_COUNT = 10;
    static final int MAX_QUARTER_DB = 24;

    private static final int DAX_PARAM_TUNING_DEVICE = 4;
    private static final int DAX_PARAM_CONTROL = 5;
    private static final int DAX_CONTROL_PROFILE_PARAMETER = 0x01000000;
    private static final int DAX_CONTROL_PROFILE_COUNT = 0x03000000;
    private static final int DAX_CONTROL_PROFILE = 0x0a000000;
    private static final int DAX_GEQ_BAND_GAINS = 110;
    private static final int SPATIALIZER_PARAM_TUNING_DEVICE = 258;
    private static final int SPATIALIZER_PARAM_ENGINE = 288;
    private static final int SPATIALIZER_PARAM_ROTATION = 304;
    private static final int MISOUND_PARAM_EQ_BAND = 2;
    private static final int MISOUND_PARAM_ENABLE = 25;
    private static final int MISOUND_PARAM_VOLUME = 30;
    private static final int MISOUND_PARAM_PROFILE = 31;
    private static final double[] BAND_POWER_WEIGHTS = {
            0.515778203461701, 0.0595808856305005, 0.0635958585638682, 0.0510354248576938,
            0.0486095359318, 0.0520256348938256, 0.0470545576568983, 0.0434010166097646,
            0.0431295031207997, 0.0757893792731479
    };

    private AthensBoseEffect() {}

    static void setEnabled(AudioEffect effect, boolean misound, boolean enabled) {
        if (!misound) {
            check(DolbyAtmosController.setDapEnabled(effect, enabled), "Dolby enable state");
            return;
        }
        final int value = enabled ? 1 : 0;
        final int parameterStatus = effect.setParameter(MISOUND_PARAM_ENABLE, value);
        if (enabled) {
            check(parameterStatus, "DSP enable");
        }
        final int effectStatus = effect.setEnabled(enabled);
        check(parameterStatus, "DSP enable state");
        check(effectStatus, "audio effect enable state");
    }

    static byte[] speakerTuningDevice(String id) {
        final byte[] device = id.getBytes(StandardCharsets.US_ASCII);
        return littleEndian(Integer.BYTES + device.length).putInt(0).put(device).array();
    }

    static void setDolbyTuningDevice(AudioEffect effect, String id) {
        check(effect.setParameter(DAX_PARAM_TUNING_DEVICE, speakerTuningDevice(id)),
                "Dolby speaker tuning");
    }

    static boolean setSpatializerEngine(SpatializerHelper spatializer, int engine) {
        return setSpatializerParameter(spatializer, SPATIALIZER_PARAM_ENGINE, ints(engine));
    }

    static boolean setSpatializerTuning(SpatializerHelper spatializer, String id, int rotation) {
        return setSpatializerParameter(spatializer, SPATIALIZER_PARAM_ROTATION, ints(rotation))
                && setSpatializerParameter(
                        spatializer, SPATIALIZER_PARAM_TUNING_DEVICE, speakerTuningDevice(id));
    }

    private static boolean setSpatializerParameter(SpatializerHelper spatializer, int param,
            byte[] value) {
        try {
            // The spatializer can be enabled before the output has an effect engine.
            return spatializer.getOutput() != 0
                    && spatializer.setEffectParameterIfAvailable(param, value);
        } catch (IllegalStateException | IllegalArgumentException | ServiceSpecificException e) {
            return false;
        }
    }

    static byte[] dolbyProfile(int profile) {
        return ints(DAX_CONTROL_PROFILE, 1, profile);
    }

    static void setProfile(AudioEffect effect, boolean misound, int profile) {
        check(misound ? effect.setParameter(MISOUND_PARAM_PROFILE, profile)
                        : effect.setParameter(DAX_PARAM_CONTROL, dolbyProfile(profile)),
                "effect profile");
    }

    static void setMiSoundVolume(AudioEffect effect, int index) {
        check(effect.setParameter(MISOUND_PARAM_VOLUME, index), "MiSound speaker volume");
    }

    static void setEqualizer(AudioEffect effect, boolean misound, int[] quarterDb) {
        final float[] gains = normalizedGains(quarterDb);
        if (misound) {
            for (int band = 0; band < BAND_COUNT; band++) {
                final byte[] value = Float.toString(gains[band])
                        .getBytes(StandardCharsets.US_ASCII);
                check(effect.setParameter(ints(MISOUND_PARAM_EQ_BAND, band), value),
                        "MiSound equalizer band " + band);
            }
            return;
        }

        final ByteBuffer count = littleEndian(3 * Integer.BYTES).putInt(DAX_CONTROL_PROFILE_COUNT);
        check(effect.getParameter(DAX_CONTROL_PROFILE_COUNT + DAX_PARAM_CONTROL, count.array()),
                "Dolby profile count");
        final int profileCount = count.getInt(0);
        if (profileCount < 1 || profileCount > 32) {
            throw new IllegalStateException("Unexpected Dolby profile count: " + profileCount);
        }
        for (int profile = 0; profile < profileCount; profile++) {
            check(effect.setParameter(DAX_PARAM_CONTROL, dolbyEqualizer(profile, gains)),
                    "Dolby equalizer profile " + profile);
        }
    }

    static float[] normalizedGains(int[] quarterDb) {
        final float[] gains = new float[BAND_COUNT];
        double power = 0;
        for (int band = 0; band < BAND_COUNT; band++) {
            gains[band] = quarterDb[band] / 4f;
            power += BAND_POWER_WEIGHTS[band] * Math.pow(10, gains[band] / 10.0);
        }
        final float offset = (float) (-10 * Math.log10(power));
        for (int band = 0; band < BAND_COUNT; band++) {
            gains[band] += offset;
        }
        return gains;
    }

    static byte[] dolbyEqualizer(int profile, float[] gains) {
        final ByteBuffer data = littleEndian((4 + 2 * BAND_COUNT) * Integer.BYTES);
        data.putInt(DAX_CONTROL_PROFILE_PARAMETER).putInt(2 * BAND_COUNT + 1)
                .putInt(profile).putInt(DAX_GEQ_BAND_GAINS);
        for (int band = 0; band < BAND_COUNT; band++) {
            final float next = gains[Math.min(band + 1, BAND_COUNT - 1)];
            data.putInt((int) (16 * gains[band])).putInt((int) (8 * (gains[band] + next)));
        }
        return data.array();
    }

    private static byte[] ints(int... values) {
        final ByteBuffer data = littleEndian(values.length * Integer.BYTES);
        for (int value : values) {
            data.putInt(value);
        }
        return data.array();
    }

    private static ByteBuffer littleEndian(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void check(int status, String operation) {
        if (status < AudioEffect.SUCCESS) {
            throw new IllegalStateException(operation + " failed: " + status);
        }
    }
}

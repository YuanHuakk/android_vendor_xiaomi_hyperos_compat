/*
 * Copyright (C) 2026 The Android Open Source Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.audio;

import android.app.ActivityManager;
import android.app.ActivityManagerInternal;
import android.app.ActivityTaskManager;
import android.app.AppGlobals;
import android.app.TaskStackListener;
import android.content.ContentResolver;
import android.database.ContentObserver;
import android.media.AudioAttributes;
import android.media.AudioDeviceAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioSystem;
import android.media.ISpatializerCallback;
import android.media.audiofx.AudioEffect;
import android.os.Handler;
import android.os.Process;
import android.os.RemoteException;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Slog;

import com.android.internal.util.ArrayUtils;
import com.android.server.LocalServices;

import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.IntSupplier;

/** Owns the Athens output-mix effects on AudioService's handler. */
final class AthensBoseController {
    private static final String TAG = "AthensBoseController";
    // Keep these Settings.Secure keys in sync with the Athens sound effects page.
    private static final String ENABLED = "athens_audio_effect_enabled";
    private static final String MODE = "athens_audio_effect";
    private static final String WIRED_MODE = "athens_audio_effect_wired";
    private static final String BLUETOOTH_MODE = "athens_audio_effect_bluetooth";
    private static final String PRESET = "athens_audio_preset";
    private static final String EQUALIZER = "athens_audio_eq";
    private static final String GAME_AUDIO = "athens_bose_game_audio";
    private static final String LEGACY_DOLBY = "dolby_atmos_enabled";
    private static final int UNCONFIGURED = -2;
    private static final int OFF = -1;
    private static final int CLASSIC = 0;
    private static final int BALANCED = 1;
    private static final int LEGACY_DOLBY_MODE = 2;
    private static final int DEFAULT = 0;
    private static final int SURROUND = 1;
    private static final int CLEAR_VOICE = 2;
    private static final int CUSTOM = 3;
    private static final long VOLUME_UPDATE_DELAY_MS = 100;
    private static final long EFFECT_RETRY_DELAY_MS = 250;
    private static final int MAX_EFFECT_RETRIES = 3;
    private static final String DEFAULT_SPEAKER_TUNING = "default_internal_speaker";
    private static final int[] FLAT_GAINS = new int[AthensBoseEffect.BAND_COUNT];
    private static final AudioAttributes MEDIA =
            new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build();
    private static final AudioAttributes GAME =
            new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).build();

    private final ContentResolver mResolver;
    private final AudioSystemAdapter mAudioSystem;
    private final Handler mHandler;
    private final SpatializerHelper mSpatializer;
    private final IntSupplier mSpeakerVolume;
    private final LinkedHashMap<Integer, Integer> mPlayingDolbyProfiles = new LinkedHashMap<>();
    private final Runnable mReadForeground = this::readForegroundPackage;
    private final Runnable mUpdateVolume = this::refresh;
    private final Runnable mRetryEffects = this::applyCurrentEffects;
    private AthensBoseTuning mTuning;
    private AthensBoseGameTuning mGameTuning;
    private AudioEffect mDolby;
    private AudioEffect mMiSound;
    private int mAppliedMode = UNCONFIGURED;
    private List<AudioDeviceAttributes> mAppliedRoute = List.of();
    private int mAppliedPreset = UNCONFIGURED;
    private int mAppliedProfile = UNCONFIGURED;
    private int mAppliedVolume = UNCONFIGURED;
    private String mAppliedTuningDevice;
    private String mRequestedDolbyTuningDevice;
    private String mAppliedSpatializerDevice;
    private int mAppliedSpatializerEngine = UNCONFIGURED;
    private int mAppliedSpatializerRotation = UNCONFIGURED;
    private int[] mAppliedEqualizer;
    private int mRotation;
    private int mPlaybackDolbyProfile = DEFAULT;
    private String mForegroundPackage;
    private int mForegroundUid = Process.INVALID_UID;
    private String mAppliedGameCommand;
    private List<AudioDeviceAttributes> mAppliedGameRoute = List.of();
    private boolean mStarted;
    private boolean mOnSpeaker;
    private int mEffectRetries;
    private volatile String mState = "not started";

    AthensBoseController(ContentResolver resolver, AudioSystemAdapter audioSystem, Handler handler,
            SpatializerHelper spatializer, IntSupplier speakerVolume) {
        mResolver = resolver;
        mAudioSystem = audioSystem;
        mHandler = handler;
        mSpatializer = spatializer;
        mSpeakerVolume = speakerVolume;
    }

    void start() {
        mTuning = AthensBoseTuning.load();
        mGameTuning = AthensBoseGameTuning.load();
        mStarted = true;
        final ContentObserver observer = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange) {
                refresh();
            }
        };
        for (String key : List.of(ENABLED, MODE, WIRED_MODE, BLUETOOTH_MODE,
                PRESET, EQUALIZER, GAME_AUDIO, LEGACY_DOLBY)) {
            mResolver.registerContentObserver(Settings.Secure.getUriFor(key), false, observer,
                    UserHandle.USER_ALL);
        }
        mSpatializer.registerStateCallback(new ISpatializerCallback.Stub() {
            @Override
            public void dispatchSpatializerEnabledChanged(boolean enabled) {
                mHandler.post(AthensBoseController.this::refresh);
            }

            @Override
            public void dispatchSpatializerAvailableChanged(boolean available) {
                mHandler.post(AthensBoseController.this::refresh);
            }
        });
        if (mGameTuning.hasPresets()) {
            try {
                ActivityTaskManager.getService().registerTaskStackListener(new TaskStackListener() {
                    @Override
                    public void onTaskStackChanged() {
                        mHandler.removeCallbacks(mReadForeground);
                        mHandler.post(mReadForeground);
                    }

                    @Override
                    public void onTaskMovedToFront(ActivityManager.RunningTaskInfo taskInfo) {
                        onTaskStackChanged();
                    }

                    @Override
                    public void onTaskFocusChanged(int taskId, boolean focused) {
                        if (focused) {
                            onTaskStackChanged();
                        }
                    }
                });
            } catch (RemoteException e) {
                Slog.w(TAG, "Unable to observe foreground audio presets", e);
            }
            readForegroundPackage();
        }
        refresh();
    }

    private void readForegroundPackage() {
        try {
            final ActivityTaskManager.RootTaskInfo task =
                    ActivityTaskManager.getService().getFocusedRootTaskInfo();
            final String foreground =
                    task == null || !task.isVisible || task.topActivity == null ? null
                            : task.topActivity.getPackageName();
            int uid = Process.INVALID_UID;
            if (foreground != null) {
                uid = task.topActivityInfo != null && task.topActivityInfo.applicationInfo != null
                        ? task.topActivityInfo.applicationInfo.uid
                        : AppGlobals.getPackageManager().getPackageUid(foreground, 0, task.userId);
            }
            if (!Objects.equals(mForegroundPackage, foreground) || mForegroundUid != uid) {
                mForegroundPackage = foreground;
                mForegroundUid = uid;
                refresh();
            }
        } catch (RemoteException e) {
            Slog.w(TAG, "Unable to read foreground audio profile", e);
            if (mForegroundPackage != null) {
                mForegroundPackage = null;
                mForegroundUid = Process.INVALID_UID;
                refresh();
            }
        }
    }

    void onAudioServerRestarted() {
        releaseEffects();
        mAppliedGameCommand = null;
        refresh();
    }

    void onUserSwitched() {
        mForegroundPackage = null;
        mForegroundUid = Process.INVALID_UID;
        mPlaybackDolbyProfile = getCurrentPlaybackDolbyProfile();
        refresh();
        if (mStarted && mGameTuning.hasPresets()) {
            mHandler.removeCallbacks(mReadForeground);
            mHandler.post(mReadForeground);
        }
    }

    void restoreEffects() {
        if (!mStarted) {
            return;
        }
        // The vendor engine can lose its settings while the media device stays the same.
        if (mAppliedMode != OFF) {
            mAppliedMode = UNCONFIGURED;
        }
        mAppliedSpatializerEngine = UNCONFIGURED;
        mAppliedSpatializerDevice = null;
        refresh();
    }

    void onSpatializerReset() {
        mAppliedSpatializerEngine = UNCONFIGURED;
        mAppliedSpatializerDevice = null;
        if (isBoseMode(mAppliedMode)) {
            mAppliedPreset = UNCONFIGURED;
        }
        refresh();
    }

    void onRotationChanged(int rotation) {
        mRotation = rotation;
        if (mOnSpeaker && isBoseMode(mAppliedMode) && readSetting(PRESET, DEFAULT) == SURROUND) {
            refresh();
        }
    }

    void onVolumeChanged() {
        if (mOnSpeaker && isBoseMode(mAppliedMode)) {
            mHandler.removeCallbacks(mUpdateVolume);
            mHandler.postDelayed(mUpdateVolume, VOLUME_UPDATE_DELAY_MS);
        }
    }

    void onPlaybackConfigChange(List<AudioPlaybackConfiguration> configs) {
        if (!mStarted || !mTuning.usesDolbyAppProfiles()) {
            return;
        }
        final LinkedHashSet<Integer> playingUids = new LinkedHashSet<>();
        configs.stream()
                .filter(config -> config.getPlayerState()
                        == AudioPlaybackConfiguration.PLAYER_STATE_STARTED)
                .filter(config -> UserHandle.isApp(config.getClientUid()))
                .filter(config -> AudioAttributes.toLegacyStreamType(config.getAudioAttributes())
                        == AudioSystem.STREAM_MUSIC)
                .sorted(Comparator.comparingInt(AudioPlaybackConfiguration::getPlayerInterfaceId))
                .forEach(config -> playingUids.add(config.getClientUid()));

        // Continue using the earliest app that still has a playing track.
        mPlayingDolbyProfiles.keySet().retainAll(playingUids);
        for (int uid : playingUids) {
            mPlayingDolbyProfiles.computeIfAbsent(uid, this::getDolbyProfileForUid);
        }
        final int profile = getCurrentPlaybackDolbyProfile();
        if (profile != mPlaybackDolbyProfile) {
            mPlaybackDolbyProfile = profile;
            if (mOnSpeaker && mAppliedMode == CLASSIC && mAppliedPreset != CLEAR_VOICE) {
                refresh();
            }
        }
    }

    private int getCurrentPlaybackDolbyProfile() {
        final int[] currentProfiles = LocalServices.getService(ActivityManagerInternal.class)
                .getCurrentProfileIds();
        for (Map.Entry<Integer, Integer> playback : mPlayingDolbyProfiles.entrySet()) {
            if (ArrayUtils.contains(currentProfiles, UserHandle.getUserId(playback.getKey()))) {
                return playback.getValue();
            }
        }
        return DEFAULT;
    }

    private int getDolbyProfileForUid(int uid) {
        try {
            final String[] packages = AppGlobals.getPackageManager().getPackagesForUid(uid);
            return packages == null || packages.length == 0 ? DEFAULT
                    : mTuning.getDolbyProfile(packages[0]);
        } catch (RemoteException e) {
            Slog.w(TAG, "Unable to resolve the playing app for Dolby tuning", e);
            return DEFAULT;
        }
    }

    void refresh() {
        mHandler.removeCallbacks(mRetryEffects);
        mEffectRetries = 0;
        applyCurrentEffects();
    }

    private void scheduleEffectsRetry() {
        if (mEffectRetries < MAX_EFFECT_RETRIES) {
            mEffectRetries++;
            mHandler.postDelayed(mRetryEffects, EFFECT_RETRY_DELAY_MS * mEffectRetries);
        }
    }

    private void applyCurrentEffects() {
        if (!mStarted) {
            return;
        }
        updateGameAudio();
        final List<AudioDeviceAttributes> route =
                mAudioSystem.getDevicesForAttributes(MEDIA, /* forVolume= */ false);
        if (route.isEmpty() || !route.stream().allMatch(DolbyAtmosController::supportsDap)) {
            disableAndReleaseEffects();
            if (mOnSpeaker) {
                AudioSystem.setParameters("super_effect_type=0");
                AudioSystem.setParameters("speaker_effect_type=music");
            }
            mSpatializer.setSpeakerSpatializationOverride(null);
            mOnSpeaker = false;
            mState = "paused for media route";
            if (route.isEmpty()) {
                scheduleEffectsRetry();
            }
            return;
        }

        final boolean speaker = route.stream().allMatch(AthensBoseController::isSpeaker);
        if (!route.equals(mAppliedRoute)) {
            // DAP's device state can be reset by the HAL while the selected mode stays
            // unchanged. Reapply both the enable command and tuning on the new output.
            mAppliedMode = UNCONFIGURED;
            mAppliedSpatializerEngine = UNCONFIGURED;
        }
        if (mOnSpeaker != speaker) {
            mOnSpeaker = speaker;
            invalidateTuning();
        }
        final String modeKey = speaker ? MODE
                : route.stream().anyMatch(AthensBoseController::isBluetooth)
                        ? BLUETOOTH_MODE : WIRED_MODE;
        final int legacyEnabled = readSetting(LEGACY_DOLBY, UNCONFIGURED);
        final int fallbackMode = legacyEnabled == 1 ? LEGACY_DOLBY_MODE : CLASSIC;
        final int savedMode = readSetting(modeKey, fallbackMode);
        final int requestedMode =
                savedMode == BALANCED || savedMode == LEGACY_DOLBY_MODE ? savedMode : CLASSIC;
        final int mode = readSetting(ENABLED, legacyEnabled == 0 ? 0 : 1) == 0
                ? OFF : requestedMode;
        try {
            if (mode != mAppliedMode && !applyMode(mode)) {
                mState = "waiting for effect control";
                scheduleEffectsRetry();
                return;
            }
            mAppliedRoute = List.copyOf(route);
        } catch (RuntimeException e) {
            disableAndReleaseEffects();
            mSpatializer.setSpeakerSpatializationOverride(null);
            mState = "effect unavailable: " + e.getMessage();
            Slog.w(TAG, mState, e);
            scheduleEffectsRetry();
            return;
        }
        final int preset = speaker && isBoseMode(mode) ? readSetting(PRESET, DEFAULT) : DEFAULT;
        try {
            final boolean tuningReady = mode == LEGACY_DOLBY_MODE
                    ? configureLegacyDolby() : configurePreset(mode, preset);
            mState = switch (mode) {
                case BALANCED -> "Balanced";
                case CLASSIC -> "Classic";
                case LEGACY_DOLBY_MODE -> "Legacy Dolby Atmos";
                default -> "off";
            };
            if (mode != OFF) {
                mState += speaker ? " speaker, preset=" + mAppliedPreset
                        + ", profile=" + mAppliedProfile
                        + (mAppliedTuningDevice != null ? ", tuning=" + mAppliedTuningDevice : "")
                        + (mAppliedPreset == SURROUND && !mSpatializer.isEnabled()
                                ? ", spatializer unavailable" : "")
                        : " external output";
            }
            if (!tuningReady) {
                mState += ", tuning pending";
                scheduleEffectsRetry();
            }
        } catch (RuntimeException e) {
            final String state = "tuning unavailable: " + e.getMessage();
            if (!mState.equals(state)) {
                Slog.w(TAG, state, e);
            }
            mState = state;
            scheduleEffectsRetry();
        }
    }

    private boolean applyMode(int mode) {
        // Instantiate the inactive effect too, so a vendor state surviving an audioserver
        // restart is cleared before we enable the requested effect.
        final boolean usesDolby = mode == CLASSIC || mode == LEGACY_DOLBY_MODE;
        final AudioEffect dolby = getOrCreateEffect(/* misound= */ false, usesDolby);
        final AudioEffect misound = getOrCreateEffect(/* misound= */ true, mode == BALANCED);
        if (mode == OFF) {
            disableAndReleaseEffects();
            mAppliedMode = OFF;
            return true;
        }
        final AudioEffect selected = usesDolby ? dolby : misound;
        final AudioEffect other = usesDolby ? misound : dolby;
        if (!selected.hasControl() || (other != null && !other.hasControl()
                && other.getEnabled())) {
            return false;
        }
        if (mAppliedMode >= CLASSIC && (mAppliedMode == BALANCED) != (mode == BALANCED)) {
            AudioSystem.setParameters("effect_switch_fade=true");
        }
        invalidateTuning();
        if (!usesDolby) {
            setEffectEnabled(dolby, false, false);
        }
        if (mode != BALANCED) {
            setEffectEnabled(misound, true, false);
        }
        if (usesDolby) {
            setEffectEnabled(dolby, false, true);
        } else if (mode == BALANCED) {
            setEffectEnabled(misound, true, true);
        }
        mAppliedMode = mode;
        return true;
    }

    private AudioEffect getOrCreateEffect(boolean misound, boolean required) {
        AudioEffect effect = misound ? mMiSound : mDolby;
        if (effect != null) {
            return effect;
        }
        final UUID uuid = misound ? AthensBoseEffect.MISOUND : AthensBoseEffect.DOLBY;
        try {
            effect = new AudioEffect(AudioEffect.EFFECT_TYPE_NULL, uuid,
                    /* priority= */ 0, /* audioSession= */ 0);
        } catch (RuntimeException e) {
            if (required) {
                throw e;
            }
            return null;
        }
        if (misound) {
            mMiSound = effect;
        } else {
            mDolby = effect;
        }
        effect.setControlStatusListener((changedEffect, hasControl) -> mHandler.post(() -> {
            if (changedEffect == (misound ? mMiSound : mDolby)) {
                mAppliedMode = UNCONFIGURED;
                if (hasControl) {
                    refresh();
                }
            }
        }));
        effect.setEnableStatusListener((changedEffect, enabled) -> mHandler.post(() -> {
            if (!enabled && changedEffect == (misound ? mMiSound : mDolby)
                    && (misound ? mAppliedMode == BALANCED
                            : mAppliedMode == CLASSIC || mAppliedMode == LEGACY_DOLBY_MODE)) {
                mAppliedMode = UNCONFIGURED;
                refresh();
            }
        }));
        return effect;
    }

    private static void setEffectEnabled(AudioEffect effect, boolean misound, boolean enabled) {
        if (effect != null && effect.hasControl()) {
            AthensBoseEffect.setEnabled(effect, misound, enabled);
        }
    }

    private boolean configureLegacyDolby() {
        final boolean presetReady = applyPreset(LEGACY_DOLBY_MODE, DEFAULT);
        final boolean spatializerReady = syncSpatializerEngine(CLASSIC);
        if (mOnSpeaker && !DEFAULT_SPEAKER_TUNING.equals(mAppliedTuningDevice)) {
            // Undo the Bose volume-band selection before leaving device tuning to DAX.
            AthensBoseEffect.setDolbyTuningDevice(mDolby, DEFAULT_SPEAKER_TUNING);
            mAppliedTuningDevice = DEFAULT_SPEAKER_TUNING;
        }
        if (mAppliedProfile != DEFAULT) {
            AthensBoseEffect.setProfile(mDolby, /* misound= */ false, DEFAULT);
            mAppliedProfile = DEFAULT;
        }
        configureEqualizer(mDolby, /* misound= */ false, DEFAULT);
        return presetReady && spatializerReady;
    }

    private boolean applyPreset(int mode, int preset) {
        if (preset == mAppliedPreset) {
            return true;
        }
        mSpatializer.setSpeakerSpatializationOverride(
                mode == OFF || !mOnSpeaker || preset == DEFAULT ? null : preset == SURROUND);
        final int stockPreset = preset == DEFAULT ? 0 : preset + 1;
        final String scene = mode == CLASSIC && preset == SURROUND ? "movie"
                : mode == CLASSIC && preset == CLEAR_VOICE ? "game" : "music";
        final int presetStatus = AudioSystem.setParameters("super_effect_type=" + stockPreset);
        final int sceneStatus = AudioSystem.setParameters("speaker_effect_type=" + scene);
        if (presetStatus != AudioSystem.SUCCESS || sceneStatus != AudioSystem.SUCCESS) {
            if (mEffectRetries == 0) {
                Slog.w(TAG, "Speaker preset " + preset + " write failed, super_effect_type="
                        + presetStatus + ", speaker_effect_type=" + sceneStatus);
            }
            mAppliedPreset = UNCONFIGURED;
            return false;
        }
        mAppliedPreset = preset;
        mAppliedSpatializerDevice = null;
        return true;
    }

    private boolean configurePreset(int mode, int setting) {
        final int preset = setting >= DEFAULT && setting <= CUSTOM ? setting : DEFAULT;
        final boolean presetReady = applyPreset(mode, preset);
        boolean spatializerReady = syncSpatializerEngine(mode == BALANCED ? BALANCED : CLASSIC);
        if (mode == OFF) {
            return presetReady && spatializerReady;
        }

        final boolean misound = mode == BALANCED;
        final AudioEffect effect = misound ? mMiSound : mDolby;
        final int profile = preset == CLEAR_VOICE ? 2
                : !misound && mOnSpeaker ? mPlaybackDolbyProfile : DEFAULT;
        final int volume = mOnSpeaker ? mSpeakerVolume.getAsInt() : 0;
        String tuningDevice = mOnSpeaker
                ? (preset == CLEAR_VOICE ? "speaker_loudness" : mTuning.getDolbyTuningDevice(volume))
                : null;
        if (preset == SURROUND && mSpatializer.isEnabled() && mSpatializer.isAvailable()) {
            final int rotation = mRotation == 0 ? 90 : mRotation;
            final String spatializerDevice = tuningDevice == null ? DEFAULT_SPEAKER_TUNING
                    : tuningDevice + (rotation == 270 ? "_270" : "_90");
            final boolean tuningMatches = spatializerDevice.equals(mAppliedSpatializerDevice)
                    && rotation == mAppliedSpatializerRotation;
            if (spatializerReady && (tuningMatches
                    || AthensBoseEffect.setSpatializerTuning(mSpatializer, spatializerDevice,
                            rotation))) {
                mAppliedSpatializerDevice = spatializerDevice;
                mAppliedSpatializerRotation = rotation;
                tuningDevice = spatializerDevice;
            } else {
                spatializerReady = false;
            }
        } else {
            mAppliedSpatializerDevice = null;
        }
        if (!misound && tuningDevice != null && !tuningDevice.equals(mRequestedDolbyTuningDevice)) {
            String appliedTuning = tuningDevice;
            try {
                AthensBoseEffect.setDolbyTuningDevice(effect, tuningDevice);
            } catch (IllegalStateException e) {
                final String nonSpatialTuning = mTuning.getDolbyTuningDevice(volume);
                if (preset != SURROUND || nonSpatialTuning == null
                        || nonSpatialTuning.equals(tuningDevice)) {
                    throw e;
                }
                // DAX can use the nonspatial tuning table while the Spatializer owns 3D.
                AthensBoseEffect.setDolbyTuningDevice(effect, nonSpatialTuning);
                appliedTuning = nonSpatialTuning;
            }
            mRequestedDolbyTuningDevice = tuningDevice;
            mAppliedTuningDevice = appliedTuning;
        }
        if (profile != mAppliedProfile) {
            AthensBoseEffect.setProfile(effect, misound, profile);
            mAppliedProfile = profile;
        }
        if (misound && mOnSpeaker && mTuning.usesMiSoundVolume() && volume != mAppliedVolume) {
            AthensBoseEffect.setMiSoundVolume(effect, volume);
            mAppliedVolume = volume;
        }
        configureEqualizer(effect, misound, preset);
        return presetReady && spatializerReady;
    }

    private boolean syncSpatializerEngine(int engine) {
        if (!mSpatializer.isEnabled() || !mSpatializer.isAvailable()) {
            mAppliedSpatializerEngine = UNCONFIGURED;
            return true;
        }
        if (engine != mAppliedSpatializerEngine
                && !AthensBoseEffect.setSpatializerEngine(mSpatializer, engine)) {
            return false;
        }
        mAppliedSpatializerEngine = engine;
        return true;
    }

    private void configureEqualizer(AudioEffect effect, boolean misound, int preset) {
        final String savedEqualizer = Settings.Secure.getStringForUser(mResolver, EQUALIZER,
                UserHandle.USER_CURRENT);
        if (savedEqualizer == null && preset != CUSTOM && mAppliedEqualizer == null) {
            return;
        }
        final int[] gains = preset == CUSTOM ? readEqualizer(savedEqualizer) : FLAT_GAINS;
        if (!Arrays.equals(gains, mAppliedEqualizer)) {
            AthensBoseEffect.setEqualizer(effect, misound, gains);
            mAppliedEqualizer = gains;
        }
    }

    private int readSetting(String key, int fallback) {
        return Settings.Secure.getIntForUser(mResolver, key, fallback, UserHandle.USER_CURRENT);
    }

    private void updateGameAudio() {
        if (!mGameTuning.hasPresets()) {
            return;
        }
        String active = null;
        List<AudioDeviceAttributes> route = List.of();
        if (UserHandle.isApp(mForegroundUid) && readSetting(GAME_AUDIO, 0) == 1) {
            route = mAudioSystem.getDevicesForAttributes(GAME, /* forVolume= */ false);
            if (!route.isEmpty()) {
                if (route.stream().allMatch(AthensBoseController::isSpeaker)) {
                    active = mGameTuning.getCommand(mForegroundPackage, true);
                } else if (route.stream().allMatch(AthensBoseController::isGameHeadset)) {
                    active = mGameTuning.getCommand(mForegroundPackage, false);
                }
            }
        }
        final String command = active != null
                ? active + ";athens_bose_game_uid=" + mForegroundUid
                : AthensBoseGameTuning.DISABLE_COMMAND + ";athens_bose_game_uid="
                        + Process.INVALID_UID;
        final List<AudioDeviceAttributes> activeRoute = active != null ? route : List.of();
        if (!command.equals(mAppliedGameCommand) || !activeRoute.equals(mAppliedGameRoute)) {
            final int status = mAudioSystem.setParameters(command);
            if (status == AudioSystem.SUCCESS) {
                mAppliedGameCommand = command;
                mAppliedGameRoute = List.copyOf(activeRoute);
            } else {
                // AudioFlinger clears the previous game's gain owner before applying a command.
                mAppliedGameCommand = null;
                mAppliedGameRoute = List.of();
            }
        }
    }

    private static int[] readEqualizer(String value) {
        if (value == null || value.length() > 4 * AthensBoseEffect.BAND_COUNT) {
            return FLAT_GAINS;
        }
        final String[] parts = value.split(",", -1);
        if (parts.length != AthensBoseEffect.BAND_COUNT) {
            return FLAT_GAINS;
        }
        final int[] gains = new int[parts.length];
        try {
            for (int i = 0; i < gains.length; i++) {
                gains[i] = Integer.parseInt(parts[i]);
                if (Math.abs((long) gains[i]) > AthensBoseEffect.MAX_QUARTER_DB) {
                    return FLAT_GAINS;
                }
            }
        } catch (NumberFormatException e) {
            return FLAT_GAINS;
        }
        return gains;
    }

    private static boolean isBoseMode(int mode) {
        return mode == CLASSIC || mode == BALANCED;
    }

    private static boolean isSpeaker(AudioDeviceAttributes device) {
        return device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                || device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE;
    }

    private static boolean isBluetooth(AudioDeviceAttributes device) {
        return switch (device.getType()) {
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST -> true;
            default -> false;
        };
    }

    private static boolean isGameHeadset(AudioDeviceAttributes device) {
        return switch (device.getType()) {
            case AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET -> true;
            default -> false;
        };
    }

    private void invalidateTuning() {
        mAppliedPreset = UNCONFIGURED;
        mAppliedProfile = UNCONFIGURED;
        mAppliedVolume = UNCONFIGURED;
        mAppliedTuningDevice = null;
        mRequestedDolbyTuningDevice = null;
        mAppliedSpatializerDevice = null;
        mAppliedEqualizer = null;
    }

    private void releaseEffects() {
        final AudioEffect dolby = mDolby;
        final AudioEffect misound = mMiSound;
        mDolby = null;
        mMiSound = null;
        mAppliedMode = UNCONFIGURED;
        mAppliedRoute = List.of();
        mAppliedSpatializerEngine = UNCONFIGURED;
        invalidateTuning();
        if (dolby != null) {
            dolby.release();
        }
        if (misound != null) {
            misound.release();
        }
    }

    private void disableAndReleaseEffects() {
        disableIfControlled(mDolby, false);
        disableIfControlled(mMiSound, true);
        releaseEffects();
    }

    private static void disableIfControlled(AudioEffect effect, boolean misound) {
        try {
            if (effect != null && effect.hasControl()) {
                AthensBoseEffect.setEnabled(effect, misound, false);
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to clear " + (misound ? "MiSound" : "Dolby"), e);
        }
    }

    String getState() {
        return mState;
    }
}

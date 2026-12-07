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

package com.android.server.display.color;

import android.app.ActivityTaskManager;
import android.app.TaskStackListener;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.hardware.display.ColorDisplayManager;
import android.hardware.display.DisplayManager;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.Settings.Secure;
import android.util.ArrayMap;
import android.util.MathUtils;
import android.util.Slog;
import android.util.Xml;
import android.view.Display;
import android.view.DisplayAddress;
import android.view.SurfaceControlHdrLayerInfoListener;

import com.android.server.display.DisplayControl;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.time.LocalTime;
import java.util.Objects;

/** Coordinates the original Athens panel effects on the color display service handler. */
final class AthensColorController implements AthensDisplayFeature.Listener {
    private static final String TAG = "AthensColor";
    private static final int UNKNOWN = -1;

    private static final int EFFECT_VIVID = 0;
    private static final int EFFECT_SATURATED = 1;
    private static final int EFFECT_ORIGINAL = 2;
    private static final int EFFECT_EYE_CARE = 3;
    private static final int EFFECT_COLOR_TEMPERATURE = 23;
    private static final int EFFECT_PAPER_COLOR = 31;
    private static final int EFFECT_RHYTHMIC = 54;
    private static final int DEFAULT_COOKIE = 255;
    private static final int COLOR_TEMPERATURE_D65 = 1;
    private static final int COLOR_TEMPERATURE_DEFAULT = 2;
    private static final int HDR_NATIVE_INTENT = 275;

    // Matches OutputColorSetting in SurfaceFlinger. Values in Settings remain unchanged.
    private static final int SATURATED_SETTING = 11256;
    private static final int STANDARD_SETTING = 11201;
    private static final int VIVID_SETTING = 11258;
    private static final int SRGB_D65_SETTING = 11267;
    private static final int SRGB_SETTING = 11268;
    private static final int ORIGINAL_SETTING = 11257;
    private static final int HDR_NATIVE_OFFSET = 1000;
    private static final long RETRY_DELAY_MS = 1000;

    private static final int CATEGORY_DEFAULT = 0;
    private static final int CATEGORY_IMAGE = 1;
    private static final int CATEGORY_READ = 2;
    private static final int RHYTHMIC_OFF = -2;
    private static final int V3_MIN_STRENGTH = 50;
    private static final int V3_MAX_STRENGTH = 255;
    private static final int V3_MAX_PAPER_TEXTURE = 35;
    private static final int V3_MAX_PAPER_COLOR = 2;

    // Per-user settings written by the Athens Night Display preferences.
    private static final String SETTING_PAPER_TEXTURE = "athens_eye_care_paper_texture";
    private static final String SETTING_PAPER_COLOR = "athens_eye_care_paper_color";
    private static final String SETTING_APP_OVERRIDES = "athens_eye_care_app_overrides";

    private final Context mContext;
    private final Handler mHandler;
    private final DisplayTransformManager mTransformManager;
    private final DisplayManager mDisplayManager;
    private final AthensDisplayFeature mDisplayFeature;
    private final boolean mEyeCareSupported;
    private final AthensPaperTextureOverlay mPaperTextureOverlay;
    private final ContentObserver mEyeCareSettingsObserver;
    private final ArrayMap<String, Integer> mAppCategories = new ArrayMap<>();
    private final ArrayMap<String, Boolean> mAppOverrides = new ArrayMap<>();
    private final Runnable mReconcile = this::reconcile;
    private final Runnable mUpdateForeground = this::updateForeground;

    private final SurfaceControlHdrLayerInfoListener mHdrListener =
            new SurfaceControlHdrLayerInfoListener() {
                @Override
                public void onHdrInfoChanged(IBinder displayToken, int numberOfHdrLayers,
                        int maxW, int maxH, int flags, float maxDesiredHdrSdrRatio) {
                    mHandler.post(() -> {
                        if (displayToken == mDisplayToken) {
                            updateHdr(numberOfHdrLayers > 0);
                        }
                    });
                }
            };

    private IBinder mDisplayToken;
    private boolean mStarted;
    private boolean mPanelOn;
    private boolean mHdr;
    private boolean mAllowHdrIntent;
    private boolean mUseNativeHdrIntent;
    private volatile long mColorIntentEpoch;
    private boolean mDisplayFeatureReady;
    private boolean mGameEffect;
    private int mUser = UserHandle.USER_NULL;
    private int mMode = UNKNOWN;
    private int mAppliedSetting = UNKNOWN;
    private int mAppliedSdrMode = UNKNOWN;
    private int mEyeStrength;
    private int mPaperTexture;
    private int mPaperColor;
    private int mAppliedEyeStrength = UNKNOWN;
    private int mAppliedPaperTexture = UNKNOWN;
    private int mAppliedPaperColor = UNKNOWN;
    private int mAppliedRhythmicCookie = UNKNOWN;
    private int mCategory = CATEGORY_DEFAULT;
    private String mForegroundPackage;

    static boolean isEnabled() {
        return SystemProperties.getBoolean("ro.vendor.display.athens_color_management", false);
    }

    AthensColorController(Context context, Handler handler, DisplayTransformManager transformManager) {
        mContext = context;
        mHandler = handler;
        mTransformManager = transformManager;
        mDisplayManager = context.getSystemService(DisplayManager.class);
        mDisplayFeature = new AthensDisplayFeature(handler, this);
        mEyeCareSupported = SystemProperties.getBoolean("ro.vendor.display.qingshan_eyecare.enable",
                false);
        mPaperTextureOverlay = mEyeCareSupported ? new AthensPaperTextureOverlay(context) : null;
        mEyeCareSettingsObserver = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange) {
                if (mUser != UserHandle.USER_NULL) {
                    loadEyeCareSettings();
                    reconcile();
                }
            }
        };
    }

    void startUser(int user) {
        if (!mStarted) {
            mStarted = true;
            mDisplayManager.registerDisplayListener(new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int displayId) {
                    onDisplayChanged(displayId);
                }

                @Override
                public void onDisplayRemoved(int displayId) {
                    onDisplayChanged(displayId);
                }

                @Override
                public void onDisplayChanged(int displayId) {
                    if (displayId == Display.DEFAULT_DISPLAY) {
                        updateDisplay();
                    }
                }
            }, mHandler, DisplayManager.EVENT_TYPE_DISPLAY_ADDED
                    | DisplayManager.EVENT_TYPE_DISPLAY_REMOVED
                    | DisplayManager.EVENT_TYPE_DISPLAY_CHANGED
                    | DisplayManager.EVENT_TYPE_DISPLAY_STATE);
            if (mEyeCareSupported) {
                registerEyeCareListeners();
            }
            mDisplayFeature.start();
        }
        if (mUser != user && mEyeCareSupported) {
            final ContentResolver resolver = mContext.getContentResolver();
            if (mUser != UserHandle.USER_NULL) {
                resolver.unregisterContentObserver(mEyeCareSettingsObserver);
            }
            resolver.registerContentObserver(Secure.getUriFor(SETTING_PAPER_TEXTURE),
                    false, mEyeCareSettingsObserver, user);
            resolver.registerContentObserver(Secure.getUriFor(SETTING_PAPER_COLOR),
                    false, mEyeCareSettingsObserver, user);
            resolver.registerContentObserver(Secure.getUriFor(SETTING_APP_OVERRIDES),
                    false, mEyeCareSettingsObserver, user);
        }
        mUser = user;
        if (mEyeCareSupported) {
            loadEyeCareSettings();
        }
        invalidateHdrIntent();
        mAppliedSetting = UNKNOWN;
        invalidatePanelEffects();
        updateDisplay();
        updateForeground();
    }

    void stopUser() {
        if (mEyeCareSupported && mUser != UserHandle.USER_NULL) {
            mContext.getContentResolver().unregisterContentObserver(mEyeCareSettingsObserver);
        }
        mUser = UserHandle.USER_NULL;
        mMode = UNKNOWN;
        invalidateHdrIntent();
        mAppliedSetting = UNKNOWN;
        mEyeStrength = 0;
        mForegroundPackage = null;
        mAppOverrides.clear();
        mCategory = CATEGORY_DEFAULT;
        reconcile();
    }

    boolean managesEyeCare() {
        return mEyeCareSupported;
    }

    boolean setColorMode(int mode) {
        if (mMode != mode) {
            mMode = mode;
            invalidateHdrIntent();
        }
        if (outputSetting(mode) == UNKNOWN) {
            mAppliedSetting = UNKNOWN;
        }
        reconcile();
        return outputSetting(mode) != UNKNOWN;
    }

    void setNightDisplay(boolean enabled, int temperature, int minTemperature, int maxTemperature) {
        if (enabled && minTemperature < maxTemperature) {
            final float warmth = MathUtils.constrainedMap(0f, 1f, minTemperature, maxTemperature,
                    temperature);
            mEyeStrength = Math.round(MathUtils.lerp(V3_MAX_STRENGTH, V3_MIN_STRENGTH, warmth));
        } else {
            mEyeStrength = enabled ? V3_MIN_STRENGTH : 0;
        }
        reconcile();
    }

    void setGameEffectActive(boolean active) {
        if (mGameEffect != active) {
            mGameEffect = active;
            invalidateHdrIntent();
            mAppliedSdrMode = UNKNOWN;
            reconcile();
        }
    }

    private void updateDisplay() {
        final Display display = mDisplayManager.getDisplay(Display.DEFAULT_DISPLAY);
        final boolean panelOn = display != null && display.getType() == Display.TYPE_INTERNAL
                && Display.isOnState(display.getState());
        final DisplayAddress address = panelOn ? display.getAddress() : null;
        final long physicalId = address == null ? DisplayAddress.INVALID_DISPLAY_ID
                : address.getPhysicalDisplayId();
        final IBinder token = physicalId == DisplayAddress.INVALID_DISPLAY_ID ? null
                : DisplayControl.getPhysicalDisplayToken(physicalId);
        if (mDisplayToken != token) {
            if (mDisplayToken != null) {
                mHdrListener.unregister(mDisplayToken);
            }
            mDisplayToken = token;
            mHdr = false;
            invalidateHdrIntent();
            mAppliedSetting = UNKNOWN;
            invalidatePanelEffects();
            if (token != null) {
                mHdrListener.register(token);
            }
        }
        mPanelOn = token != null;
        reconcile();
    }

    private void updateHdr(boolean hdr) {
        if (mPanelOn && mHdr != hdr) {
            mHdr = hdr;
            invalidateHdrIntent();
            mAllowHdrIntent = hdr && mDisplayFeatureReady && !mGameEffect
                    && mAppliedSdrMode != UNKNOWN && mAppliedSdrMode == mMode;
            invalidatePanelEffects();
            reconcile();
        }
    }

    @Override
    public void onDisplayFeatureReady() {
        mDisplayFeatureReady = true;
        invalidatePanelEffects();
        reconcile();
    }

    @Override
    public void onDisplayFeatureDisconnected() {
        mDisplayFeatureReady = false;
        invalidateHdrIntent();
        invalidatePanelEffects();
        reconcile();
    }

    @Override
    public long getColorIntentEpoch() {
        return mColorIntentEpoch;
    }

    @Override
    public void onColorIntent(int intent, long epoch) {
        // A 30000 callback reports the HAL's current intent, not an independent user
        // setting. SDR/eye-care commands can echo intent 0 during the same HDR session.
        // Feeding that echo back to SurfaceFlinger resets its rejected-intent latch and
        // can repeatedly alternate the output profile. Confirm at most once per epoch;
        // the HDR-layer lifecycle clears the hint, and SurfaceFlinger rejects bad tuples.
        if (epoch == mColorIntentEpoch && mAllowHdrIntent
                && intent == HDR_NATIVE_INTENT && !mUseNativeHdrIntent) {
            mUseNativeHdrIntent = true;
            reconcile();
        }
    }

    private void invalidateHdrIntent() {
        mColorIntentEpoch++;
        mAllowHdrIntent = false;
        mUseNativeHdrIntent = false;
    }

    private void invalidatePanelEffects() {
        mAppliedSdrMode = UNKNOWN;
        mAppliedEyeStrength = UNKNOWN;
        mAppliedPaperColor = UNKNOWN;
        mAppliedRhythmicCookie = UNKNOWN;
    }

    private void reconcile() {
        mHandler.removeCallbacks(mReconcile);
        final boolean active = mUser != UserHandle.USER_NULL;
        final int setting = active ? outputSetting(mMode) : UNKNOWN;
        final boolean useSdr = setting != UNKNOWN && mPanelOn && !mHdr && !mGameEffect;
        final int strength = useSdr && isEyeCareAllowedForForeground() ? mEyeStrength : 0;
        // Remove the independent composition layer as soon as a blocking state arrives, even
        // when SurfaceFlinger or DisplayFeature cannot yet accept the other transitions.
        final boolean textureCleared =
                !mEyeCareSupported || strength != 0 || applyPaperTexture(0);
        if (setting != UNKNOWN) {
            final int effectiveSetting = mUseNativeHdrIntent ? setting + HDR_NATIVE_OFFSET
                    : setting;
            if (effectiveSetting != mAppliedSetting) {
                if (mTransformManager.setAthensOutputColorSetting(effectiveSetting)) {
                    mAppliedSetting = effectiveSetting;
                } else {
                    retry();
                    return;
                }
            }
        }
        if (!mDisplayFeatureReady) {
            if (!textureCleared) {
                retry();
            }
            return;
        }

        if (useSdr && mAppliedSdrMode != mMode) {
            if (!applyPreset()) {
                retry();
                return;
            }
            mAppliedSdrMode = mMode;
            mAppliedEyeStrength = UNKNOWN;
            mAppliedPaperColor = UNKNOWN;
            mAppliedRhythmicCookie = UNKNOWN;
        }
        if (mEyeCareSupported && (!applyEyeCare(strength) || !textureCleared
                || (strength != 0 && !applyPaperTexture(mPaperTexture)))) {
            retry();
        }
    }

    private boolean applyPreset() {
        final int effect = switch (mMode) {
            case 0 -> EFFECT_SATURATED;
            case 266 -> EFFECT_VIVID;
            default -> EFFECT_ORIGINAL;
        };
        final int temperature = mMode == 267 ? COLOR_TEMPERATURE_D65
                : COLOR_TEMPERATURE_DEFAULT;
        // 267 and 268 share the HWC tuple. The color-temperature command updates the
        // LUT for the active mode independently of HWC's color-mode deduplication.
        return setFeature(effect, temperature, DEFAULT_COOKIE)
                && setFeature(EFFECT_COLOR_TEMPERATURE, temperature, DEFAULT_COOKIE);
    }

    private boolean applyEyeCare(int strength) {
        if (strength != mAppliedEyeStrength) {
            if (!setFeature(EFFECT_EYE_CARE, strength, strength == 0 ? 0 : DEFAULT_COOKIE)) {
                return false;
            }
            mAppliedEyeStrength = strength;
        }

        final int paperColor = strength == 0 ? 0 : mPaperColor;
        if (paperColor != mAppliedPaperColor) {
            if (!setFeature(EFFECT_PAPER_COLOR, paperColor, DEFAULT_COOKIE)) {
                return false;
            }
            mAppliedPaperColor = paperColor;
        }

        final int cookie = strength == 0 ? RHYTHMIC_OFF : rhythmicCookie();
        if (cookie != mAppliedRhythmicCookie) {
            if (!setFeature(EFFECT_RHYTHMIC, strength == 0 ? 0 : 1, strength == 0 ? 0 : cookie)) {
                return false;
            }
            mAppliedRhythmicCookie = cookie;
        }
        return true;
    }

    private boolean applyPaperTexture(int level) {
        if (!mPaperTextureOverlay.apply(level)) {
            return false;
        }
        mAppliedPaperTexture = level;
        return true;
    }

    private boolean setFeature(int effect, int value, int cookie) {
        try {
            return mDisplayFeature.setFeature(effect, value, cookie);
        } catch (RemoteException | RuntimeException e) {
            Slog.w(TAG, "DisplayFeature could not apply effect " + effect, e);
            return false;
        }
    }

    private void retry() {
        mHandler.postDelayed(mReconcile, RETRY_DELAY_MS);
    }

    private void registerEyeCareListeners() {
        loadAppCategories();
        try {
            ActivityTaskManager.getService().registerTaskStackListener(new TaskStackListener() {
                @Override
                public void onTaskStackChanged() {
                    mHandler.removeCallbacks(mUpdateForeground);
                    mHandler.post(mUpdateForeground);
                }
            });
        } catch (RemoteException e) {
            Slog.w(TAG, "Cannot observe the foreground app for QingShan", e);
        }

        final IntentFilter filter = new IntentFilter(Intent.ACTION_TIME_TICK);
        filter.addAction(Intent.ACTION_TIME_CHANGED);
        filter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        mContext.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (mEyeStrength != 0) {
                    reconcile();
                }
            }
        }, filter, null, mHandler);
    }

    private void updateForeground() {
        if (!mEyeCareSupported || mUser == UserHandle.USER_NULL) {
            return;
        }
        String foregroundPackage = null;
        try {
            final ActivityTaskManager.RootTaskInfo task =
                    ActivityTaskManager.getService().getFocusedRootTaskInfo();
            if (task != null && task.userId == mUser && task.displayId == Display.DEFAULT_DISPLAY
                    && task.isVisible && task.topActivity != null) {
                foregroundPackage = task.topActivity.getPackageName();
            }
        } catch (RemoteException e) {
            Slog.w(TAG, "Cannot read the foreground app for QingShan", e);
        }
        // A popup/task transition may briefly have no focused app. Keep the last
        // app's eye-care scope/category until a new visible app actually takes focus.
        if (foregroundPackage == null) {
            return;
        }
        if (!Objects.equals(mForegroundPackage, foregroundPackage)) {
            mForegroundPackage = foregroundPackage;
            mCategory = mAppCategories.getOrDefault(foregroundPackage, CATEGORY_DEFAULT);
            reconcile();
        }
    }

    private boolean isEyeCareAllowedForForeground() {
        return mForegroundPackage == null || mAppOverrides.getOrDefault(mForegroundPackage, true);
    }

    private void loadEyeCareSettings() {
        final ContentResolver resolver = mContext.getContentResolver();
        mPaperTexture = MathUtils.constrain(
                Secure.getIntForUser(resolver, SETTING_PAPER_TEXTURE, 0, mUser),
                0, V3_MAX_PAPER_TEXTURE);
        mPaperColor = MathUtils.constrain(
                Secure.getIntForUser(resolver, SETTING_PAPER_COLOR, 0, mUser),
                0, V3_MAX_PAPER_COLOR);
        mAppOverrides.clear();
        final String overrides = Secure.getStringForUser(resolver, SETTING_APP_OVERRIDES, mUser);
        if (overrides != null) {
            for (String entry : overrides.split(":")) {
                if (entry.length() > 1 && (entry.charAt(0) == '+' || entry.charAt(0) == '-')) {
                    mAppOverrides.put(entry.substring(1), entry.charAt(0) == '+');
                }
            }
        }
    }

    private void loadAppCategories() {
        final File config = new File(Environment.getProductDirectory(),
                "etc/displayconfig/rhythmic_app_category_list_backup.xml");
        final ArrayMap<String, Integer> categories = new ArrayMap<>();
        try (FileInputStream input = new FileInputStream(config)) {
            final XmlPullParser parser = Xml.resolvePullParser(input);
            int category = CATEGORY_DEFAULT;
            for (int event = parser.next(); event != XmlPullParser.END_DOCUMENT;
                    event = parser.next()) {
                if (event != XmlPullParser.START_TAG) {
                    continue;
                }
                if (parser.getDepth() == 3) {
                    category = switch (parser.getName()) {
                        case "rhythmic_app_category_image" -> CATEGORY_IMAGE;
                        case "rhythmic_app_category_read_v3" -> CATEGORY_READ;
                        default -> CATEGORY_DEFAULT;
                    };
                } else if (parser.getDepth() == 4 && category != CATEGORY_DEFAULT
                        && "item".equals(parser.getName())) {
                    categories.put(parser.nextText().trim(), category);
                }
            }
            mAppCategories.putAll(categories);
        } catch (IOException | XmlPullParserException e) {
            Slog.w(TAG, "Cannot read the QingShan app categories", e);
        }
    }

    private int rhythmicCookie() {
        final LocalTime time = LocalTime.now();
        return (mCategory << 16) | (time.getHour() * 60 + time.getMinute());
    }

    void dump(PrintWriter pw) {
        pw.println("Athens color: mode=" + mMode + " outputSetting=" + mAppliedSetting
                + " panelOn=" + mPanelOn + " hdr=" + mHdr + " nativeHdr=" + mUseNativeHdrIntent
                + " displayFeatureReady=" + mDisplayFeatureReady + " gameEffect=" + mGameEffect
                + " appliedSdrMode=" + mAppliedSdrMode + " eyeStrength=" + mAppliedEyeStrength
                + " paperColor=" + mAppliedPaperColor + " paperTexture=" + mAppliedPaperTexture
                + " scopeAllowed=" + isEyeCareAllowedForForeground()
                + " appCategory=" + mCategory);
    }

    private static int outputSetting(int mode) {
        return switch (mode) {
            case ColorDisplayManager.COLOR_MODE_NATURAL -> SATURATED_SETTING;
            case ColorDisplayManager.COLOR_MODE_BOOSTED -> STANDARD_SETTING;
            case 266 -> VIVID_SETTING;
            case 267 -> SRGB_D65_SETTING;
            case 268 -> SRGB_SETTING;
            case 270 -> ORIGINAL_SETTING;
            default -> UNKNOWN;
        };
    }
}

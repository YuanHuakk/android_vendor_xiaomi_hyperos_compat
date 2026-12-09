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

import static android.view.Display.DEFAULT_DISPLAY;

import static com.android.server.app.AthensJoyoseGameProfiles.MODE_FI;
import static com.android.server.app.AthensJoyoseGameProfiles.MODE_FISR;
import static com.android.server.app.AthensJoyoseGameProfiles.MODE_SR;
import static com.android.server.app.AthensJoyoseGameProfiles.SR_DEFAULT_REFRESH_RATE;

import android.app.ActivityManager;
import android.app.ActivityTaskManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.hardware.display.DisplayManager;
import android.hardware.display.DisplayManagerInternal;
import android.os.Binder;
import android.os.Handler;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IServiceCallback;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.ArrayMap;
import android.util.Slog;
import android.util.Xml;
import android.view.Display;
import android.view.DisplayAddress;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.SurfaceControlHdrLayerInfoListener;

import com.android.server.DisplayRefreshRateController;
import com.android.server.LocalServices;
import com.android.server.display.DisplayControl;
import com.android.server.display.color.ColorDisplayService.ColorDisplayServiceInternal;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.FileInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Drives the stock Athens cloud game and video display enhancements. */
final class AthensFrameEnhancementController {
    static final String CLOUD_GAME_SETTING = "gamespace_athens_cloud_game_sr";
    static final String VIDEO_SETTING = "gamespace_athens_video_enhancement";

    private static final String TAG = "AthensFrameEnhancement";
    private static final String CONFIG = "/odm/etc/display/ui_service_cloud_config.xml";
    private static final String DESCRIPTOR = "vendor.xiaomi.hardware.framemaster.IFrameMaster";
    private static final String SERVICE = DESCRIPTOR + "/default";
    private static final String CALLBACK_DESCRIPTOR = DESCRIPTOR + "Callback";
    private static final int REGISTER_CALLBACK = IBinder.FIRST_CALL_TRANSACTION + 4;
    private static final int PHYSICAL_MODE_REQUEST = 0;
    private static final int MODE_HOLD = 1;
    private static final int MODE_RELEASE = 2;
    private static final String MODE_REQUEST_SOURCE = "framemaster";
    private static final int MEMC_STATUS = 1;
    private static final int LDSR_STATUS = 9;
    private static final int EFFECT_MEMC = 1;
    private static final int EFFECT_LDSR = 2;
    private static final String CLOUD_GAME_STATUS_SOURCE = "DUALDPU_CLOUDGAME";
    private static final String VIDEO_STATUS_SOURCE = "DUALDPU_VIDEOMEMC";
    private static final String NATIVE_GAME_STATUS_SOURCE = "DUALDPU_GAMEMEMC";
    private static final String SCENE_FPS_SESSION_PROPERTY = "sys.athens.scene_fps_session";
    private static final int BACKEND_FAILURE = 6;
    private static final int COMMAND_DEFERRED = 7;
    private static final int COMMAND_REJECTED = 8;
    private static final int SWITCHING = 10;
    // IFrameMaster is hosted in ODM. The stock system_ext client has a different hash.
    private static final String HASH = "be57c68fe4876b8f5de9d3bcf662d0d35e71fa60";
    private static final int CLOUD_GAME = 1;
    private static final int VIDEO = 2;
    private static final int NATIVE_GAME = 3;
    private static final int NATIVE_GAME_COMMAND_INTERVAL_MS = 600;
    private static final int NATIVE_GAME_BYPASS_RECHECK_MS = 2000;
    private static final int NATIVE_GAME_MODE_REQUEST_TIMEOUT_MS = 400;
    private static final int NATIVE_PHYSICAL_PREPARATION_TIMEOUT_MS = 2000;
    // The 406 native-game worker queues for 200 ms, then waits up to 710 ms for Novatek.
    private static final int EFFECT_CONFIRMATION_TIMEOUT_MS = 2000;
    private static final int SWITCH_DELAY_MS = 400;
    private static final int RESET_RETRY_MS = 1000;
    private static final int RESET_RECOVERY_MS = 30_000;
    private static final int MAX_RESET_RETRIES = 3;
    private static final String RESET = "SceneID:0000";
    private static final Pattern CLOUD_PROFILE = Pattern.compile(
            "LDSR:1,LDSRMode:1,LDSRV2Mode:0x22,Sharpness:1,SharpnessMode:1");
    private static final Pattern VIDEO_PROFILE = Pattern.compile(
            "Category:1,MEMC:1,MEMCMode:2,TargetFPS:60,LDSR:1,LDSRMode:[13],"
                    + "LDSRV2Mode:0x(?:12|22),SDR2HDR:1,SDR2HDRMode:0x(?:616|636),"
                    + "3DLUT:1,3DLUTMode:6");

    private record Scene(int kind, int userId, String activity, String profile, int refreshRate,
            int taskId, int nativeGameMode, long vectorGeneration, int temporaryRestoreRate) {
        Scene(int kind, int userId, String activity, String profile, int refreshRate) {
            this(kind, userId, activity, profile, refreshRate,
                    ActivityTaskManager.INVALID_TASK_ID, 0, 0, 0);
        }

        boolean matchesNativeSelection(ActivityTaskManager.RootTaskInfo task, int mode) {
            return kind == NATIVE_GAME && task.userId == userId && task.taskId == taskId
                    && mode == nativeGameMode && activity.equals(task.topActivity.getPackageName());
        }

        boolean usesImageMemc() {
            return vectorGeneration == 0 && requiresMemcTransition();
        }

        boolean requiresMemcTransition() {
            return kind == NATIVE_GAME && nativeGameMode == AthensJoyoseGameProfiles.MODE_FI
                    && AthensJoyoseGameProfiles.stockEmvCommand(activity) != null;
        }

        boolean isStandaloneSr() {
            return kind == NATIVE_GAME && nativeGameMode == MODE_SR;
        }

        int requiredEffects() {
            return switch (kind) {
                case CLOUD_GAME -> EFFECT_LDSR;
                case VIDEO -> EFFECT_MEMC | EFFECT_LDSR;
                case NATIVE_GAME -> switch (nativeGameMode) {
                    case MODE_FI -> EFFECT_MEMC;
                    case MODE_SR -> EFFECT_LDSR;
                    case MODE_FISR -> EFFECT_MEMC | EFFECT_LDSR;
                    default -> 0;
                };
                default -> 0;
            };
        }

        boolean matchesEffectSource(String source) {
            return switch (kind) {
                case CLOUD_GAME -> CLOUD_GAME_STATUS_SOURCE.equals(source);
                case VIDEO -> VIDEO_STATUS_SOURCE.equals(source);
                case NATIVE_GAME -> NATIVE_GAME_STATUS_SOURCE.equals(source);
                default -> false;
            };
        }
    }
    private record Connection(IBinder binder, IBinder.DeathRecipient deathRecipient) {}

    private record PhysicalPreparation(int userId, String packageName, int leafTaskId,
            int modeId, int originalRate) {
        boolean matches(ActivityTaskManager.RootTaskInfo task, int requestedMode) {
            return task != null && userId == task.userId && requestedMode == MODE_SR
                    && packageName.equals(task.topActivity.getPackageName())
                    && AthensJoyoseGameSession.foregroundLeaf(task, packageName) == leafTaskId;
        }
    }

    private final Context mContext;
    private final Handler mHandler;
    private final DisplayManager mDisplayManager;
    private final DisplayManagerInternal mDisplayManagerInternal;
    private final Function<Display, ActivityTaskManager.RootTaskInfo> mEligibleTask;
    private final BooleanSupplier mGameHdrBusy;
    private final Runnable mReevaluate;
    private final AthensJoyoseGameSession mNativeGameSession;
    private final AthensEmvSession mEmvSession;
    private final Runnable mEnable = this::enableIfCurrent;
    private final Runnable mFinishReset = this::finishReset;
    private final Runnable mRetryReset = this::retryReset;
    private final Runnable mExpireNativeGameModeRequest = this::expireNativeGameModeRequest;
    private final Runnable mExpirePhysicalPreparation = this::expirePhysicalPreparation;
    private final Runnable mExpireEffectConfirmation = () -> {
        Slog.w(TAG, "FrameMaster did not confirm the requested effects");
        rejectActiveScene();
    };
    private final Map<String, String> mCloudProfiles;
    private final Map<String, String> mVideoProfiles;
    private final SurfaceControlHdrLayerInfoListener mHdrListener =
            new SurfaceControlHdrLayerInfoListener() {
                @Override
                public void onHdrInfoChanged(IBinder displayToken, int numberOfHdrLayers,
                        int maxWidth, int maxHeight, int flags, float ratio) {
                    mHandler.post(() -> {
                        if (displayToken == mHdrDisplayToken) {
                            mHdrVisible = numberOfHdrLayers > 0;
                            mReevaluate.run();
                        }
                    });
                }
            };

    private Scene mPending;
    private Scene mActive;
    private Scene mRejectedScene;
    private Scene mLastDeferredScene;
    private long mNativeRetryDelay;
    private boolean mResetRequired;
    private boolean mResetPending;
    private boolean mResetSwitching;
    private boolean mResetTransitionEnded;
    private int mResetAttempts;
    private long mLastNativeGameCommand;
    private long mNativeGameBypassCheckAt;
    private int mHeldNativeGameModeId;
    private boolean mEmvSwitchStarted;
    private PhysicalPreparation mPhysicalPreparation;
    private PhysicalPreparation mFailedPhysicalPreparation;
    private long mEffectAcceptanceUntil;
    private int mConfirmedEffects;
    private int mSubmittedNativeLeafTaskId = ActivityTaskManager.INVALID_TASK_ID;
    private IBinder mVerifiedSnapshotService;
    private Connection mConnection;
    private FrameMasterCallback mCallback;
    private IBinder mHdrDisplayToken;
    private boolean mHdrVisible;

    static AthensFrameEnhancementController create(Context context, Handler handler,
            Function<Display, ActivityTaskManager.RootTaskInfo> eligibleTask,
            BooleanSupplier gameHdrBusy, Runnable reevaluate,
            AthensThermalModeSink thermalSink) {
        setSceneFpsSession("");
        setMemcPacing(false);
        final Map<String, String> cloud = new ArrayMap<>();
        final Map<String, String> video = new ArrayMap<>();
        try (FileInputStream stream = new FileInputStream(CONFIG)) {
            XmlPullParser parser = Xml.newPullParser();
            parser.setInput(stream, "UTF-8");
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.getEventType() != XmlPullParser.START_TAG
                        || !"cloud-data-item".equals(parser.getName())) {
                    continue;
                }
                final String module = parser.getAttributeValue(null, "moduleName");
                if ("cloudgame".equals(module)) {
                    readProfiles(parser.getAttributeValue(null, "moduleString"), CLOUD_PROFILE,
                            cloud);
                } else if ("dualdpu".equals(module)) {
                    readProfiles(parser.getAttributeValue(null, "moduleString"), VIDEO_PROFILE,
                            video);
                }
            }
        } catch (IOException | XmlPullParserException | JSONException | RuntimeException e) {
            Slog.w(TAG, "Cannot load stock display enhancement profiles", e);
            cloud.clear();
            video.clear();
        }
        final AthensFrameEnhancementController controller = new AthensFrameEnhancementController(
                context, handler, eligibleTask, gameHdrBusy, reevaluate,
                cloud, video, thermalSink);
        if (cloud.isEmpty() && video.isEmpty() && !controller.mNativeGameSession.hasProfiles()) {
            return null;
        }
        controller.watchService();
        return controller;
    }

    private AthensFrameEnhancementController(Context context, Handler handler,
            Function<Display, ActivityTaskManager.RootTaskInfo> eligibleTask,
            BooleanSupplier gameHdrBusy, Runnable reevaluate,
            Map<String, String> cloud,
            Map<String, String> video,
            AthensThermalModeSink thermalSink) {
        mContext = context;
        mHandler = handler;
        mDisplayManager = context.getSystemService(DisplayManager.class);
        mDisplayManagerInternal = LocalServices.getService(DisplayManagerInternal.class);
        mEligibleTask = eligibleTask;
        mGameHdrBusy = gameHdrBusy;
        mReevaluate = reevaluate;
        mNativeGameSession = new AthensJoyoseGameSession(context, handler, reevaluate, thermalSink);
        mEmvSession = AthensEmvSession.create(context, handler, reevaluate,
                mNativeGameSession.getMiVkProfile());
        mCloudProfiles = cloud;
        mVideoProfiles = video;
        if (mNativeGameSession.hasProfiles()) {
            final ContentObserver refreshRateObserver = new ContentObserver(handler) {
                @Override
                public void onChange(boolean selfChange) {
                    mFailedPhysicalPreparation = null;
                    mReevaluate.run();
                }
            };
            context.getContentResolver().registerContentObserver(Settings.System.getUriFor(
                    Settings.System.MIN_REFRESH_RATE), false, refreshRateObserver,
                    UserHandle.USER_ALL);
            context.getContentResolver().registerContentObserver(Settings.System.getUriFor(
                    Settings.System.PEAK_REFRESH_RATE), false, refreshRateObserver,
                    UserHandle.USER_ALL);
            context.getContentResolver().registerContentObserver(Settings.System.getUriFor(
                    Settings.System.REFRESH_RATE_CONFIG_CUSTOM), false, refreshRateObserver,
                    UserHandle.USER_ALL);
            context.getContentResolver().registerContentObserver(Settings.Secure.getUriFor(
                    AthensJoyoseGameSession.SETTING), false, refreshRateObserver,
                    UserHandle.USER_ALL);
        }
    }

    boolean isBusy() {
        return mActive != null || mPhysicalPreparation != null;
    }

    /** The legacy HDR controller yields only once the selected native mode can be submitted. */
    boolean hasEligibleNativeGame(Display display) {
        try {
            final ActivityTaskManager.RootTaskInfo task = mEligibleTask.apply(display);
            if (task == null) return false;
            final int mode = getNativeGameMode(task);
            if (isRejectedNativeGame(task, mode) || !mNativeGameSession.supportsPackage(
                    task.topActivity.getPackageName(), mode)) return false;
            if (hasOtherActiveOutput()) return false;
            final int panelHz = getPhysicalRefreshRate(display);
            if (mHdrVisible || panelHz <= 0) return false;
            return (isNativeGameRate(panelHz)
                    && getNativeGameScene(display, task, panelHz, mode) != null)
                    || (ServiceManager.checkService(SERVICE) != null
                            && findPhysicalPreparation(display, task, panelHz, mode) != null);
        } catch (RuntimeException e) {
            Slog.w(TAG, "Cannot check the native game display scene", e);
            return false;
        }
    }

    void update() {
        if (mConnection != null && !mConnection.binder().isBinderAlive()) {
            clearConnection();
        }
        validatePhysicalPreparation();
        Scene desired = getEligibleScene();
        if (mHeldNativeGameModeId != 0 && (!Objects.equals(desired, mActive)
                || !isNativeGameModeStillCurrent())) {
            releaseNativeGameMode();
            mResetRequired = true;
        }
        if (mResetPending || mHandler.hasCallbacks(mRetryReset)) return;
        if (mPhysicalPreparation != null && mActive == null
                && (desired == null || desired.kind() != NATIVE_GAME)) {
            return;
        }
        if (mRejectedScene != null && mRejectedScene.kind() != NATIVE_GAME) {
            if (mRejectedScene.equals(desired)) {
                desired = null;
            } else {
                mRejectedScene = null;
            }
        }
        if (desired != null && (desired.equals(mPending) || (!mResetRequired
                && desired.equals(mActive) && mConnection != null))) {
            return;
        }

        mHandler.removeCallbacks(mEnable);
        mPending = null;
        if (mActive != null) {
            mResetRequired = true;
            stopConfirmedEffects();
            if (mResetAttempts > MAX_RESET_RETRIES) return;
            final long commandDelay = mActive.kind() == NATIVE_GAME ? remainingNativeGameDelay() : 0;
            if (commandDelay > 0) {
                mHandler.postDelayed(mRetryReset, commandDelay);
                return;
            }
            mResetAttempts++;
            final int refreshRate = mActive.kind() == NATIVE_GAME
                    ? nativeGameResetRate(mActive)
                    : getUserRefreshRate(UserHandle.USER_CURRENT);
            if (!send(mActive.kind(), false, refreshRate, RESET)) {
                scheduleResetRetry();
                return;
            }
            // Keep both controllers blocked for the stock reset's settling interval.
            mResetPending = true;
            mResetTransitionEnded = false;
            mHandler.postDelayed(mFinishReset, mActive.kind() == NATIVE_GAME
                    ? EFFECT_CONFIRMATION_TIMEOUT_MS : SWITCH_DELAY_MS);
            return;
        }
        if (desired != null) {
            mPending = desired;
            mHandler.postDelayed(mEnable, desired.kind() == NATIVE_GAME
                    ? Math.max(SWITCH_DELAY_MS, remainingNativeGameDelay()) : SWITCH_DELAY_MS);
        } else {
            prepareNativeDisplay();
        }
    }

    private int nativeGameResetRate(Scene scene) {
        if (scene.temporaryRestoreRate() == 0) {
            return mNativeGameSession.resetRefreshRate(scene.refreshRate());
        }
        // The original physical rate can come from an app-specific refresh vote.
        return scene.temporaryRestoreRate();
    }

    private long remainingNativeGameDelay() {
        return Math.max(0, mLastNativeGameCommand + NATIVE_GAME_COMMAND_INTERVAL_MS
                - SystemClock.uptimeMillis());
    }

    private void finishReset() {
        mResetPending = false;
        if (mResetSwitching || (mActive != null && mActive.kind() == NATIVE_GAME
                && !mResetTransitionEnded)) {
            // A deferred native command can produce no transition at all. Retry its reset.
            mResetSwitching = false;
            scheduleResetRetry();
            return;
        }
        if (mConnection != null && mConnection.binder().isBinderAlive()
                && ServiceManager.checkService(SERVICE) == mConnection.binder()) {
            if (mActive != null && mActive.kind() == VIDEO) setVideoEffectActive(false);
            mActive = null;
            mResetRequired = false;
            mNativeGameBypassCheckAt = 0;
        } else {
            clearConnection();
        }
        mResetAttempts = 0;
        mReevaluate.run();
    }

    private void retryReset() {
        if (mResetAttempts > MAX_RESET_RETRIES && mActive != null && mActive.kind() == NATIVE_GAME) {
            mResetAttempts = MAX_RESET_RETRIES;
        }
        mReevaluate.run();
    }

    private void scheduleResetRetry() {
        if (mResetAttempts <= MAX_RESET_RETRIES) {
            // Stock checks bypass again after a foreground change, only if it is still needed.
            final long delay = mActive != null && mActive.kind() == NATIVE_GAME
                    ? Math.max(RESET_RETRY_MS, mNativeGameBypassCheckAt - SystemClock.uptimeMillis())
                    : RESET_RETRY_MS;
            mHandler.postDelayed(mRetryReset, delay);
        } else if (mActive != null && mActive.kind() == NATIVE_GAME) {
            // A competing stock client may hold the display past the quick retries.
            mHandler.postDelayed(mRetryReset, RESET_RECOVERY_MS);
        }
    }

    private void enableIfCurrent() {
        final Scene pending = mPending;
        mPending = null;
        if (pending == null || mActive != null || !pending.equals(getEligibleScene())) return;
        final boolean nativeGame = pending.kind() == NATIVE_GAME;
        final boolean video = pending.kind() == VIDEO;
        final boolean held = !nativeGame || holdNativeGameMode(pending);
        if (video) setVideoEffectActive(true);
        if (!held || !send(pending.kind(), true, pending.refreshRate(), pending.profile())) {
            if (video) setVideoEffectActive(false);
            if (nativeGame) {
                if (!held && mPhysicalPreparation != null) {
                    mFailedPhysicalPreparation = mPhysicalPreparation;
                }
                releaseNativeGameMode();
                deferNativeScene(pending);
            }
            return;
        }
        mActive = pending;
        mNativeGameBypassCheckAt = 0;
        mHandler.postDelayed(mExpireEffectConfirmation, EFFECT_CONFIRMATION_TIMEOUT_MS);
        if (nativeGame) {
            mHandler.removeCallbacks(mExpirePhysicalPreparation);
            mSubmittedNativeLeafTaskId = mNativeGameSession.getTrackedTaskId();
            mHandler.postDelayed(mExpireNativeGameModeRequest, NATIVE_GAME_MODE_REQUEST_TIMEOUT_MS);
        }
    }

    private static void setVideoEffectActive(boolean active) {
        final ColorDisplayServiceInternal colors =
                LocalServices.getService(ColorDisplayServiceInternal.class);
        if (colors != null) colors.setAthensVideoEffectActive(active);
    }

    private boolean holdNativeGameMode(Scene scene) {
        try {
            if (getVerifiedService() == null) return false;
            final Display display = mDisplayManager.getDisplay(DEFAULT_DISPLAY);
            if (mDisplayManagerInternal == null || display == null
                    || getPhysicalRefreshRate(display) != scene.refreshRate()) {
                return false;
            }
            final int modeId = display.getMode().getModeId();
            final boolean outsideGlobalBounds = !scene.isStandaloneSr()
                    && !isWithinUserRefreshRateBounds(scene.userId(), scene.refreshRate());
            if (scene.isStandaloneSr()) {
                final PhysicalPreparation current = mPhysicalPreparation;
                final ActivityTaskManager.RootTaskInfo task = mEligibleTask.apply(display);
                if (current == null || current.modeId() != modeId
                        || task == null || !current.matches(task, getNativeGameMode(task))
                        || !canUsePhysicalPreparation(display, current)) return false;
            } else if (outsideGlobalBounds) {
                final ActivityTaskManager.RootTaskInfo task = mEligibleTask.apply(display);
                if (task == null || !scene.matchesNativeSelection(task, getNativeGameMode(task))
                        || !matchesAppRefreshRate(display, scene.activity(), scene.userId(),
                                scene.refreshRate())) return false;
            }
            final boolean temporary = scene.isStandaloneSr() || outsideGlobalBounds;
            if (!mDisplayManagerInternal.setAthensGamePhysicalDisplayMode(modeId, temporary)) {
                return false;
            }
            mHeldNativeGameModeId = modeId;
            return isNativeGameModeStillCurrent()
                    && getPhysicalRefreshRate(display) == scene.refreshRate();
        } catch (RemoteException | RuntimeException e) {
            Slog.w(TAG, "Cannot prepare FrameMaster for native game display mode", e);
            return false;
        }
    }

    private boolean isNativeGameModeStillCurrent() {
        final Display display = mDisplayManager.getDisplay(DEFAULT_DISPLAY);
        return display != null && display.getState() == Display.STATE_ON
                && display.getMode().getModeId() == mHeldNativeGameModeId;
    }

    private void releaseNativeGameMode() {
        mHandler.removeCallbacks(mExpirePhysicalPreparation);
        mHandler.removeCallbacks(mExpireNativeGameModeRequest);
        stopConfirmedEffects();
        mEmvSwitchStarted = false;
        mSubmittedNativeLeafTaskId = ActivityTaskManager.INVALID_TASK_ID;
        if (mActive != null && mActive.vectorGeneration() != 0) {
            mEmvSession.reject(mActive.vectorGeneration());
        }
        if (mHeldNativeGameModeId != 0 || mPhysicalPreparation != null) {
            final PhysicalPreparation preparation = mPhysicalPreparation;
            mDisplayManagerInternal.setAthensGamePhysicalDisplayMode(0);
            mHeldNativeGameModeId = 0;
            mPhysicalPreparation = null;
            if (preparation != null
                    && mNativeGameSession.getTrackedTaskId() == preparation.leafTaskId()) {
                mNativeGameSession.clear();
            }
        }
    }

    private void stopConfirmedEffects() {
        mHandler.removeCallbacks(mExpireEffectConfirmation);
        mEffectAcceptanceUntil = 0;
        mConfirmedEffects = 0;
        setSceneFpsSession("");
        setMemcPacing(false);
    }

    private void expireNativeGameModeRequest() {
        if (mActive == null || mActive.kind() != NATIVE_GAME || mHeldNativeGameModeId == 0) return;
        Slog.w(TAG, "FrameMaster native game mode request timed out");
        rejectActiveScene();
    }

    private void rejectActiveScene() {
        if (mActive == null || mActive.vectorGeneration() == 0) {
            mRejectedScene = mActive;
        }
        resetActiveScene();
    }

    private void resetActiveScene() {
        releaseNativeGameMode();
        mResetRequired = true;
        mReevaluate.run();
    }

    private void deferNativeScene(Scene scene) {
        if (scene.vectorGeneration() != 0) {
            mEmvSession.reject(scene.vectorGeneration());
            mReevaluate.run();
            return;
        }
        mRejectedScene = scene;
        mNativeRetryDelay = scene.equals(mLastDeferredScene)
                ? Math.min(RESET_RECOVERY_MS, mNativeRetryDelay * 2) : NATIVE_GAME_BYPASS_RECHECK_MS;
        mLastDeferredScene = scene;
        // Registration wakes us if the service is absent. Retry a busy service only while
        // this exact foreground request still owns the deferral.
        if (ServiceManager.checkService(SERVICE) != null) {
            mHandler.postDelayed(() -> {
                if (mRejectedScene != scene) return;
                mRejectedScene = null;
                mReevaluate.run();
            }, mNativeRetryDelay);
        }
        mReevaluate.run();
    }

    private Scene getEligibleScene() {
        final Scene scene = getEligibleImageScene();
        if (mEmvSession == null) return scene;
        if (scene == null || !scene.usesImageMemc() || scene.refreshRate() != 120
                || !AthensEmvSession.GAME.equals(scene.activity())) {
            mEmvSession.clear();
            return scene;
        }
        final Display display = mDisplayManager.getDisplay(DEFAULT_DISPLAY);
        final ActivityTaskManager.RootTaskInfo task = mEligibleTask.apply(display);
        if (task == null || !scene.matchesNativeSelection(task, scene.nativeGameMode())) {
            mEmvSession.clear();
            return null;
        }
        if (!hasPerGameEmvConsent(task)) {
            mEmvSession.clear();
            return scene;
        }
        final int leafTaskId = AthensJoyoseGameSession.foregroundLeaf(task, scene.activity());
        if (leafTaskId != mNativeGameSession.getTrackedTaskId()) {
            mEmvSession.clear();
            return null;
        }
        final long generation = mEmvSession.update(task, display, leafTaskId);
        if (generation == 0) return scene;
        return new Scene(scene.kind(), scene.userId(), scene.activity(),
                AthensJoyoseGameProfiles.externalMotionVectorCommand(scene.activity()),
                scene.refreshRate(), scene.taskId(), scene.nativeGameMode(), generation,
                scene.temporaryRestoreRate());
    }

    private boolean hasPerGameEmvConsent(ActivityTaskManager.RootTaskInfo task) {
        if (task.userId != ActivityManager.getCurrentUser()) return false;
        final int mode = getDefaultNativeGameMode(task.userId);
        return mode == AthensJoyoseGameProfiles.MODE_FI
                || mode == AthensJoyoseGameProfiles.MODE_FISR;
    }

    private boolean armCurrentExternalMotionVectors(Scene scene) {
        if (!isNativeGameModeStillCurrent() || !scene.equals(getEligibleScene())) return false;
        final Display display = mDisplayManager.getDisplay(DEFAULT_DISPLAY);
        final ActivityTaskManager.RootTaskInfo task = mEligibleTask.apply(display);
        return task != null && scene.matchesNativeSelection(task, scene.nativeGameMode())
                && hasPerGameEmvConsent(task)
                && AthensJoyoseGameSession.foregroundLeaf(task, scene.activity())
                        == mSubmittedNativeLeafTaskId
                && mEmvSession.arm(scene.vectorGeneration(), task, display,
                        mSubmittedNativeLeafTaskId);
    }

    private Scene getEligibleImageScene() {
        try {
            final Display display = mDisplayManager.getDisplay(DEFAULT_DISPLAY);
            final ActivityTaskManager.RootTaskInfo task = mEligibleTask.apply(display);
            final int currentNativeMode = task == null
                    ? getDefaultNativeGameMode(UserHandle.USER_CURRENT) : getNativeGameMode(task);
            if (currentNativeMode == 0 && mRejectedScene != null
                    && mRejectedScene.kind() == NATIVE_GAME) {
                mRejectedScene = null;
            }
            final boolean legacyHdrBusy = mGameHdrBusy.getAsBoolean();
            if (!isEnabled(CLOUD_GAME_SETTING, UserHandle.USER_CURRENT)
                    && !isEnabled(VIDEO_SETTING, UserHandle.USER_CURRENT)
                    && currentNativeMode == 0) {
                mNativeGameSession.clear();
                if (mHdrDisplayToken != null) {
                    mHdrListener.unregister(mHdrDisplayToken);
                    mHdrDisplayToken = null;
                    mHdrVisible = false;
                }
                return null;
            }
            if (task != null && mActive != null && mActive.kind() == NATIVE_GAME
                    && mNativeGameBypassCheckAt == 0
                    && (task.taskId != mActive.taskId() || task.userId != mActive.userId()
                            || !mActive.activity().equals(task.topActivity.getPackageName()))) {
                mNativeGameBypassCheckAt = SystemClock.uptimeMillis() + NATIVE_GAME_BYPASS_RECHECK_MS;
            }
            if (task == null || hasOtherActiveOutput()) {
                mNativeGameSession.clear();
                return null;
            }

            final String packageName = task.topActivity.getPackageName();
            final String activity = task.topActivity.flattenToString();
            final String cloud = mCloudProfiles.get(packageName);
            final String video = mVideoProfiles.get(activity);
            final boolean cloudEnabled = cloud != null && isEnabled(CLOUD_GAME_SETTING, task.userId);
            final boolean videoEnabled = video != null && isEnabled(VIDEO_SETTING, task.userId);
            final int nativeMode = currentNativeMode;
            final boolean nativeRejected = isRejectedNativeGame(task, nativeMode);
            if (mRejectedScene != null && mRejectedScene.kind() == NATIVE_GAME && !nativeRejected) {
                mRejectedScene = null;
            }
            final boolean nativeEnabled = nativeMode != 0
                    && !nativeRejected && mNativeGameSession.supportsPackage(packageName, nativeMode);
            if (!nativeEnabled && (legacyHdrBusy || (!cloudEnabled && !videoEnabled))) {
                mNativeGameSession.clear();
                return null;
            }
            final int panelHz = getPhysicalRefreshRate(display);
            if (panelHz == 0 || mHdrVisible) {
                if (mPhysicalPreparation == null || mHdrVisible) mNativeGameSession.clear();
                return null;
            }
            if (nativeEnabled && (nativeMode == MODE_SR || isNativeGameRate(panelHz))) {
                // Keep sampling an eligible game while legacy HDR owns the display.
                final Scene nativeScene = getNativeGameScene(display, task, panelHz, nativeMode);
                if (nativeScene != null && !legacyHdrBusy) return nativeScene;
                if (nativeMode == MODE_SR && (mPhysicalPreparation != null
                        || findPhysicalPreparation(display, task, panelHz, nativeMode) != null)) {
                    return null;
                }
            } else {
                mNativeGameSession.clear();
            }
            if (legacyHdrBusy) return null;
            final int refreshRate = getUserRefreshRate(task.userId);
            if (panelHz != refreshRate) return null;
            if (videoEnabled && (display.getRotation() == Surface.ROTATION_90
                    || display.getRotation() == Surface.ROTATION_270)) {
                return new Scene(VIDEO, task.userId, activity, video, refreshRate);
            }
            return cloudEnabled
                    ? new Scene(CLOUD_GAME, task.userId, packageName, cloud, refreshRate) : null;
        } catch (RuntimeException e) {
            mNativeGameSession.clear();
            Slog.w(TAG, "Cannot read the foreground display scene", e);
            return null;
        }
    }

    private boolean hasOtherActiveOutput() {
        for (Display display : mDisplayManager.getDisplays()) {
            if (display.getDisplayId() != DEFAULT_DISPLAY && display.getState() == Display.STATE_ON) {
                return true;
            }
        }
        return false;
    }

    private boolean isRejectedNativeGame(ActivityTaskManager.RootTaskInfo task, int mode) {
        return mRejectedScene != null && mRejectedScene.matchesNativeSelection(task, mode);
    }

    private Scene getNativeGameScene(Display display, ActivityTaskManager.RootTaskInfo task,
            int panelHz, int mode) {
        final PhysicalPreparation preparation = mPhysicalPreparation;
        final String packageName = task.topActivity.getPackageName();
        if (mode == MODE_SR) {
            if (panelHz != SR_DEFAULT_REFRESH_RATE || preparation == null
                    || !preparation.matches(task, mode)) return null;
        } else if (!isWithinUserRefreshRateBounds(task.userId, panelHz)
                && !matchesAppRefreshRate(display, packageName, task.userId, panelHz)) {
            mNativeGameSession.clear();
            return null;
        }
        final AthensJoyoseGameSession.GameProfile profile =
                mNativeGameSession.evaluate(task, panelHz, mode);
        if (profile == null || !isNativeGameRate(profile.targetHz())) return null;
        return new Scene(NATIVE_GAME, task.userId, packageName,
                profile.command(), profile.targetHz(), task.taskId, mode, 0,
                mode == MODE_SR ? preparation.originalRate() : 0);
    }

    private PhysicalPreparation findPhysicalPreparation(Display display,
            ActivityTaskManager.RootTaskInfo task, int panelHz, int mode) {
        if (mode != MODE_SR || panelHz <= 0 || mDisplayManagerInternal == null
                || (mFailedPhysicalPreparation != null
                        && mFailedPhysicalPreparation.matches(task, mode))) {
            return null;
        }
        final int modeId = getStandaloneSrPhysicalModeId(display);
        if (modeId == 0 || !mNativeGameSession.canPrepareStandaloneSr(task, panelHz)) return null;
        final String packageName = task.topActivity.getPackageName();
        return new PhysicalPreparation(task.userId, packageName,
                mNativeGameSession.getTrackedTaskId(), modeId, panelHz);
    }

    /** Starts the bounded panel vote without issuing a FrameMaster effect command. */
    private void prepareNativeDisplay() {
        if (mPhysicalPreparation != null || mHdrVisible || mGameHdrBusy.getAsBoolean()) return;
        try {
            if (hasOtherActiveOutput()) return;
            final Display display = mDisplayManager.getDisplay(DEFAULT_DISPLAY);
            final ActivityTaskManager.RootTaskInfo task = mEligibleTask.apply(display);
            if (task == null) return;
            final int mode = getNativeGameMode(task);
            if (isRejectedNativeGame(task, mode)) return;
            final PhysicalPreparation candidate = findPhysicalPreparation(display, task,
                    getPhysicalRefreshRate(display), mode);
            if (candidate == null || getVerifiedService() == null) return;
            mPhysicalPreparation = candidate;
            if (!mDisplayManagerInternal.setAthensGamePhysicalDisplayMode(candidate.modeId(),
                    true)) {
                failPhysicalPreparation();
                mHandler.post(mReevaluate);
                return;
            }
            mHandler.postDelayed(mExpirePhysicalPreparation, NATIVE_PHYSICAL_PREPARATION_TIMEOUT_MS);
            // A panel already at 60 Hz may not emit another display change.
            mHandler.post(mReevaluate);
            Slog.i(TAG, "Preparing standalone game LDSR physical rate=" + SR_DEFAULT_REFRESH_RATE);
        } catch (RemoteException | RuntimeException e) {
            if (mPhysicalPreparation != null) {
                failPhysicalPreparation();
                mHandler.post(mReevaluate);
            }
            Slog.w(TAG, "Cannot prepare the native game physical rate", e);
        }
    }

    private boolean canUsePhysicalPreparation(Display display, PhysicalPreparation preparation) {
        return getStandaloneSrPhysicalModeId(display) == preparation.modeId()
                && !mHdrVisible && !mGameHdrBusy.getAsBoolean() && !hasOtherActiveOutput()
                && hasVerifiedFrameMaster();
    }

    private void validatePhysicalPreparation() {
        if (mPhysicalPreparation == null && mFailedPhysicalPreparation == null) return;
        try {
            final Display display = mDisplayManager.getDisplay(DEFAULT_DISPLAY);
            final ActivityTaskManager.RootTaskInfo task = mEligibleTask.apply(display);
            final int mode = task == null ? 0 : getNativeGameMode(task);
            if (mFailedPhysicalPreparation != null
                    && !mFailedPhysicalPreparation.matches(task, mode)) {
                mFailedPhysicalPreparation = null;
            }
            final PhysicalPreparation preparation = mPhysicalPreparation;
            if (preparation == null) return;
            if (!preparation.matches(task, mode)
                    || !canUsePhysicalPreparation(display, preparation)) {
                releaseNativeGameMode();
                if (mActive != null) mResetRequired = true;
                return;
            }
            // SurfaceFlinger and DisplayManager may briefly disagree during a real mode change.
            final int panelHz = getPhysicalRefreshRate(display);
            if (mActive == null && panelHz > 0
                    && !mNativeGameSession.canPrepareStandaloneSr(task, panelHz)) {
                releaseNativeGameMode();
                return;
            }
            if (!mDisplayManagerInternal.setAthensGamePhysicalDisplayMode(preparation.modeId(),
                    true)) {
                failPhysicalPreparation();
            }
        } catch (RuntimeException e) {
            if (mPhysicalPreparation != null) failPhysicalPreparation();
            Slog.w(TAG, "Cannot revalidate the native game physical rate", e);
        }
    }

    private void failPhysicalPreparation() {
        mFailedPhysicalPreparation = mPhysicalPreparation;
        releaseNativeGameMode();
        if (mActive != null) mResetRequired = true;
    }

    private void expirePhysicalPreparation() {
        if (mPhysicalPreparation == null || mActive != null) return;
        failPhysicalPreparation();
        Slog.w(TAG, "Native game physical preparation did not reach a usable profile");
        mReevaluate.run();
    }

    private int getStandaloneSrPhysicalModeId(Display display) {
        if (display == null || display.getType() != Display.TYPE_INTERNAL) return 0;
        final Display.Mode current = display.getMode();
        if (!current.isSynthetic()
                && Math.round(current.getRefreshRate()) == SR_DEFAULT_REFRESH_RATE) {
            return current.getModeId();
        }
        for (Display.Mode mode : display.getSupportedModes()) {
            if (!mode.isSynthetic() && Math.round(mode.getRefreshRate()) == SR_DEFAULT_REFRESH_RATE
                    && mode.getPhysicalWidth() == current.getPhysicalWidth()
                    && mode.getPhysicalHeight() == current.getPhysicalHeight()) {
                return mode.getModeId();
            }
        }
        return 0;
    }

    private boolean hasVerifiedFrameMaster() {
        final IBinder verified = mVerifiedSnapshotService;
        return verified != null && verified.isBinderAlive() && ServiceManager.checkService(SERVICE) == verified;
    }

    private static boolean isNativeGameRate(int rate) {
        return rate == 60 || rate == 120 || rate == 144 || rate == 165 || rate == 185;
    }

    private int getPhysicalRefreshRate(Display display) {
        final DisplayAddress address = display.getAddress();
        if (address == null) return 0;
        final long physicalId = address.getPhysicalDisplayId();
        if (physicalId == DisplayAddress.INVALID_DISPLAY_ID) return 0;
        final SurfaceControl.StaticDisplayInfo panel = SurfaceControl.getStaticDisplayInfo(physicalId);
        if (panel == null || !panel.isInternal) return 0;
        final IBinder token = DisplayControl.getPhysicalDisplayToken(physicalId);
        if (token == null) return 0;
        if (token != mHdrDisplayToken) {
            if (mHdrDisplayToken != null) mHdrListener.unregister(mHdrDisplayToken);
            mHdrDisplayToken = null;
            mHdrVisible = false;
            mHdrListener.register(token);
            mHdrDisplayToken = token;
        }

        final Display.Mode mode = display.getMode();
        if (mode.isSynthetic()) return 0;
        final int refreshRate = Math.round(mode.getRefreshRate());
        final SurfaceControl.DynamicDisplayInfo info =
                SurfaceControl.getDynamicDisplayInfo(physicalId);
        if (info == null || info.supportedDisplayModes == null) return 0;
        for (SurfaceControl.DisplayMode physicalMode : info.supportedDisplayModes) {
            if (physicalMode.id == info.activeDisplayModeId) {
                return Math.round(physicalMode.peakRefreshRate) == refreshRate ? refreshRate : 0;
            }
        }
        return 0;
    }

    private ActivityTaskManager.RootTaskInfo getMatchingNativeGameTask(String packageName,
            int leafTaskId, int userId) {
        final Display display = mDisplayManager.getDisplay(DEFAULT_DISPLAY);
        final ActivityTaskManager.RootTaskInfo task = mEligibleTask.apply(display);
        return task != null && task.userId == userId
                && packageName.equals(task.topActivity.getPackageName())
                && AthensJoyoseGameSession.foregroundLeaf(task, packageName) == leafTaskId
                ? task : null;
    }

    private int getSupportedNativeGameModes(String packageName) {
        int supportedModes = 0;
        if (mNativeGameSession.supportsPackage(packageName, AthensJoyoseGameProfiles.MODE_FI)) {
            supportedModes |= AthensJoyoseGameProfiles.MODE_FI;
        }
        if (mNativeGameSession.supportsPackage(packageName, AthensJoyoseGameProfiles.MODE_SR)) {
            supportedModes |= AthensJoyoseGameProfiles.MODE_SR;
        }
        if (mNativeGameSession.supportsPackage(packageName, AthensJoyoseGameProfiles.MODE_FISR)) {
            supportedModes |= AthensJoyoseGameProfiles.MODE_FISR;
        }
        return supportedModes;
    }

    private int getNativeGameMode(ActivityTaskManager.RootTaskInfo task) {
        // GameSpace owns the enhancement mode; ignore stale MIUI per-game overrides.
        return getDefaultNativeGameMode(task.userId);
    }

    private int getDefaultNativeGameMode(int userId) {
        final int mode = Settings.Secure.getIntForUser(mContext.getContentResolver(),
                AthensJoyoseGameSession.SETTING, 0, userId);
        return mode == 1 || mode == 2 || mode == 4 ? mode : 0;
    }

    private boolean isEnabled(String setting, int userId) {
        return Settings.Secure.getIntForUser(mContext.getContentResolver(), setting, 0, userId) == 1;
    }

    private int getUserRefreshRate(int userId) {
        final float peak = Settings.System.getFloatForUser(mContext.getContentResolver(),
                Settings.System.PEAK_REFRESH_RATE, 120f, userId);
        return Math.round(peak) == 60 ? 60 : 120;
    }

    private boolean isWithinUserRefreshRateBounds(int userId, int hz) {
        float min = Settings.System.getFloatForUser(mContext.getContentResolver(),
                Settings.System.MIN_REFRESH_RATE, 0f, userId);
        final float peak = Settings.System.getFloatForUser(mContext.getContentResolver(),
                Settings.System.PEAK_REFRESH_RATE, Float.POSITIVE_INFINITY, userId);
        if (min == Float.POSITIVE_INFINITY) {
            final Display display = mDisplayManager.getDisplay(DEFAULT_DISPLAY);
            if (display == null) return false;
            min = 0;
            for (Display.Mode mode : display.getSupportedModes()) {
                if (!mode.isSynthetic()) min = Math.max(min, Math.round(mode.getRefreshRate()));
            }
        }
        return hz >= min && (peak == 0f || hz <= peak);
    }

    private boolean matchesAppRefreshRate(Display display, String pkg, int userId, int hz) {
        if (userId != ActivityManager.getCurrentUser()) return false;
        final String config = Settings.System.getStringForUser(mContext.getContentResolver(),
                Settings.System.REFRESH_RATE_CONFIG_CUSTOM, userId);
        final Display.Mode current = display.getMode();
        final Display.Mode[] modes = display.getSupportedModes();
        return DisplayRefreshRateController.parseAppRefreshRateConfig(config,
                rate -> Arrays.stream(modes).anyMatch(mode -> !mode.isSynthetic()
                        && mode.getPhysicalWidth() == current.getPhysicalWidth()
                        && mode.getPhysicalHeight() == current.getPhysicalHeight()
                        && Math.round(mode.getRefreshRate()) == rate)).getOrDefault(pkg, -1) == hz;
    }

    private void watchService() {
        try {
            ServiceManager.registerForNotifications(SERVICE, new IServiceCallback.Stub() {
                @Override
                public void onRegistration(String name, IBinder binder) {
                    if (!SERVICE.equals(name) || binder == null) return;
                    mHandler.post(() -> {
                        if (!binder.isBinderAlive()
                                || ServiceManager.checkService(SERVICE) != binder
                                || (mConnection != null && mConnection.binder() == binder)) {
                            return;
                        }
                        clearConnection();
                        verifySnapshotService(binder);
                        mFailedPhysicalPreparation = null;
                        mRejectedScene = null;
                        mHandler.removeCallbacks(mRetryReset);
                        mResetAttempts = 0;
                        mReevaluate.run();
                    });
                }
            });
        } catch (RemoteException | RuntimeException e) {
            Slog.w(TAG, "Cannot watch FrameMaster service registration", e);
        }
    }

    private void verifySnapshotService(IBinder binder) {
        try {
            if (matchesStock(binder) && binder.isBinderAlive()) {
                mVerifiedSnapshotService = binder;
            }
        } catch (RemoteException | RuntimeException e) {
            Slog.w(TAG, "Cannot verify the FrameMaster capability", e);
        }
    }

    private IBinder getVerifiedService() throws RemoteException {
        final IBinder binder = ServiceManager.checkService(SERVICE);
        if (mConnection != null && mConnection.binder() == binder && binder.isBinderAlive()) {
            return binder;
        }
        clearConnection();
        if (binder == null || !binder.isBinderAlive() || !matchesStock(binder)) return null;
        final IBinder.DeathRecipient deathRecipient = () -> mHandler.post(() -> {
            if (mConnection != null && mConnection.binder() == binder) {
                clearConnection();
                mHandler.removeCallbacks(mRetryReset);
                mResetAttempts = 0;
                mReevaluate.run();
            }
        });
        binder.linkToDeath(deathRecipient, 0);
        mConnection = new Connection(binder, deathRecipient);
        mVerifiedSnapshotService = binder;
        return binder;
    }

    private void clearConnection() {
        mVerifiedSnapshotService = null;
        releaseNativeGameMode();
        if (mConnection != null) {
            mConnection.binder().unlinkToDeath(mConnection.deathRecipient(), 0);
            mConnection = null;
        }
        mHandler.removeCallbacks(mFinishReset);
        mResetPending = false;
        mResetSwitching = false;
        // A lost service may have applied the scene or died before applying its reset.
        if (mActive != null) mResetRequired = true;
    }

    private final class FrameMasterCallback extends Binder implements IBinder.DeathRecipient {
        private final IBinder mService;

        FrameMasterCallback(IBinder service) {
            mService = service;
            attachInterface(null, CALLBACK_DESCRIPTOR);
            markVintfStability();
        }

        @Override
        public void binderDied() {
            mHandler.post(() -> {
                if (mCallback != this) return;
                mCallback = null;
                if (mConnection == null || mConnection.binder() != mService) {
                    mHandler.removeCallbacks(mRetryReset);
                    mResetAttempts = 0;
                    mReevaluate.run();
                }
            });
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code == IBinder.FIRST_CALL_TRANSACTION) {
                if ((flags & IBinder.FLAG_ONEWAY) == 0) return false;
                data.enforceInterface(CALLBACK_DESCRIPTOR);
                final int event = data.readInt();
                if (event != PHYSICAL_MODE_REQUEST && event != BACKEND_FAILURE
                        && event != COMMAND_DEFERRED && event != COMMAND_REJECTED && event != SWITCHING
                        && event != MEMC_STATUS && event != LDSR_STATUS) {
                    return true;
                }
                final int status = data.readInt();
                final int parameter = data.readInt();
                if ((event != PHYSICAL_MODE_REQUEST && event != MEMC_STATUS && event != LDSR_STATUS
                        && parameter != CLOUD_GAME
                        && parameter != VIDEO && parameter != NATIVE_GAME)
                        || data.dataAvail() > 1024) return true;
                final String command = data.readString();
                data.enforceNoDataAvail();
                mHandler.post(() -> onCallback(this, event, status, parameter, command));
                return true;
            }
            if (code == IBinder.LAST_CALL_TRANSACTION || code == IBinder.LAST_CALL_TRANSACTION - 1) {
                if (reply == null) return false;
                data.enforceInterface(CALLBACK_DESCRIPTOR);
                data.enforceNoDataAvail();
                reply.writeNoException();
                if (code == IBinder.LAST_CALL_TRANSACTION) reply.writeInt(1);
                else reply.writeString(HASH);
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    }

    private boolean ensureCallback(IBinder service) throws RemoteException {
        if (mCallback != null && mCallback.mService.isBinderAlive()) {
            return mCallback.mService == service;
        }
        final FrameMasterCallback callback = new FrameMasterCallback(service);
        service.linkToDeath(callback, 0);
        final Parcel data = Parcel.obtain(service);
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeStrongBinder(callback);
            if (!service.transact(REGISTER_CALLBACK, data, null, IBinder.FLAG_ONEWAY)) return false;
            // ODM stores callbacks in a fixed table with no unregister transaction.
            mCallback = callback;
            return true;
        } finally {
            data.recycle();
            if (mCallback != callback) service.unlinkToDeath(callback, 0);
        }
    }

    static boolean matchesFailure(int event, int status, int scene, String command, int expectedScene,
            boolean enabled, String profile) {
        return (event == BACKEND_FAILURE || event == COMMAND_REJECTED)
                && status == (enabled ? 1 : 0) && scene == expectedScene
                && quoteProfile(profile).equals(command);
    }

    static boolean matchesNativeDeferral(int event, int status, int scene, String command,
            boolean enabled, String profile) {
        return event == COMMAND_DEFERRED && status == (enabled ? 1 : 0) && scene == NATIVE_GAME
                && quoteProfile(profile).equals(command);
    }

    private void onCallback(FrameMasterCallback callback, int event, int status, int scene,
            String command) {
        if (mCallback != callback || mConnection == null
                || mConnection.binder() != callback.mService || mActive == null) return;
        if (event == COMMAND_DEFERRED && mActive.kind() == NATIVE_GAME) {
            if (mResetPending && matchesNativeDeferral(event, status, scene, command, false, RESET)) {
                mResetPending = false;
                mResetSwitching = false;
                mHandler.removeCallbacks(mFinishReset);
                scheduleResetRetry();
            } else if (!mResetRequired && mHandler.hasCallbacks(mExpireNativeGameModeRequest)
                    && matchesNativeDeferral(event, status, scene, command, true,
                            mActive.profile())) {
                // cmdCheck deferred this exact request before the physical-mode or ASIC call.
                final Scene deferred = mActive;
                releaseNativeGameMode();
                mActive = null;
                deferNativeScene(deferred);
            }
            return;
        }
        if (event == PHYSICAL_MODE_REQUEST) {
            // Event 0 has no scene ID. It can confirm only our pre-armed case 3 request.
            if (mActive.kind() != NATIVE_GAME || !MODE_REQUEST_SOURCE.equals(command)) return;
            if (status == MODE_HOLD && scene == mActive.refreshRate() && !mResetRequired
                    && mHeldNativeGameModeId != 0 && isNativeGameModeStillCurrent()
                    && mHandler.hasCallbacks(mExpireNativeGameModeRequest)) {
                mHandler.removeCallbacks(mExpireNativeGameModeRequest);
                Slog.d(TAG, "FrameMaster requested native game physical rate=" + scene);
            } else if (status == MODE_RELEASE && scene == 0 && mResetRequired) {
                releaseNativeGameMode();
            }
            return;
        }
        if (event == MEMC_STATUS || event == LDSR_STATUS) {
            recordConfirmedEffect(event, status, scene, command);
            return;
        }
        if (event == SWITCHING && status == 1 && scene == NATIVE_GAME
                && mActive.vectorGeneration() != 0 && mHeldNativeGameModeId != 0 && !mResetRequired
                && quoteProfile(mActive.profile()).equals(command)) {
            mEmvSwitchStarted = true;
        }
        if (event == SWITCHING && status == 0 && mActive.kind() == scene && !mResetRequired
                && mHandler.hasCallbacks(mExpireEffectConfirmation)
                && (scene != NATIVE_GAME || (mHeldNativeGameModeId != 0
                        && !mHandler.hasCallbacks(mExpireNativeGameModeRequest)
                        && (mActive.vectorGeneration() == 0 || mEmvSwitchStarted)))
                && quoteProfile(mActive.profile()).equals(command)) {
            mEmvSwitchStarted = false;
            // Switching-end precedes both failure and effect callbacks. Only the matching
            // effect callbacks can confirm this request and start continuous pacing.
            mEffectAcceptanceUntil = SystemClock.uptimeMillis() + SWITCH_DELAY_MS;
        }
        if (event == SWITCHING && mResetPending && scene == mActive.kind()
                && quoteProfile(RESET).equals(command)) {
            if (status == 1 && !mResetSwitching) {
                mResetSwitching = true;
                mHandler.removeCallbacks(mFinishReset);
                mHandler.postDelayed(mFinishReset, RESET_RETRY_MS);
            } else if (status == 0 && mResetSwitching) {
                mResetSwitching = false;
                mResetTransitionEnded = true;
                // A backend failure can arrive immediately after the switching-end event.
                mHandler.removeCallbacks(mFinishReset);
                mHandler.postDelayed(mFinishReset, SWITCH_DELAY_MS);
            }
            return;
        }
        if (mResetPending && matchesFailure(event, status, scene, command, mActive.kind(),
                false, RESET)) {
            mResetPending = false;
            mResetSwitching = false;
            mHandler.removeCallbacks(mFinishReset);
            logFrameMasterFailure(event, scene, false);
            scheduleResetRetry();
        } else if (!mResetRequired && matchesFailure(event, status, scene, command, mActive.kind(),
                true, mActive.profile())) {
            logFrameMasterFailure(event, scene, true);
            rejectActiveScene();
        }
    }

    private void recordConfirmedEffect(int event, int status, int parameter, String source) {
        final Scene active = mActive;
        final boolean nativeGame = active.kind() == NATIVE_GAME;
        if (mResetRequired || (nativeGame && mHeldNativeGameModeId == 0)
                || !active.matchesEffectSource(source)) {
            return;
        }
        if (status == 0) {
            // ODM reports MEMC off with parameter 0, even after external motion vectors.
            final int effect = event == MEMC_STATUS && parameter == 0 ? EFFECT_MEMC
                    : event == LDSR_STATUS && parameter == active.kind() ? EFFECT_LDSR : 0;
            if ((mConfirmedEffects & effect) != 0) {
                Slog.i(TAG, "FrameMaster reported scene=" + active.kind() + " "
                        + (effect == EFFECT_MEMC ? "MEMC" : "LDSR") + " off");
                // Reset the whole profile, including any other effect in a combined profile.
                rejectActiveScene();
            }
            return;
        }
        if (status != 1 || mEffectAcceptanceUntil == 0
                || SystemClock.uptimeMillis() > mEffectAcceptanceUntil
                || (nativeGame && !isNativeGameModeStillCurrent())) {
            return;
        }
        final boolean memc = event == MEMC_STATUS
                && (nativeGame ? parameter == (active.vectorGeneration() != 0 ? 1 : 0)
                        : parameter == 0 || parameter == 1);
        final boolean ldsr = event == LDSR_STATUS && parameter == active.kind();
        if (active.usesImageMemc() && (ldsr || (event == MEMC_STATUS && parameter == 1))) {
            Slog.w(TAG, "FrameMaster reported LDSR or external MV during image-based MEMC");
            rejectActiveScene();
            return;
        }
        final int effect = memc ? EFFECT_MEMC : ldsr ? EFFECT_LDSR : 0;
        final int required = active.requiredEffects();
        if ((required & effect) == 0 || (mConfirmedEffects & effect) != 0) return;
        if (memc && active.vectorGeneration() != 0 && !armCurrentExternalMotionVectors(active)) {
            rejectActiveScene();
            return;
        }
        mConfirmedEffects |= effect;
        Slog.i(TAG, "FrameMaster reported scene=" + active.kind() + " "
                + (memc ? "MEMC" : "LDSR") + " on");
        if (mConfirmedEffects == required) {
            mEffectAcceptanceUntil = 0;
            mHandler.removeCallbacks(mExpireEffectConfirmation);
            mLastDeferredScene = null;
            if ((required & EFFECT_MEMC) != 0) {
                setMemcPacing(true);
                if (nativeGame) publishSceneFpsSession(active);
            }
        }
    }

    private void publishSceneFpsSession(Scene scene) {
        final int leafTaskId = mSubmittedNativeLeafTaskId;
        if (leafTaskId <= 0 || leafTaskId != mNativeGameSession.getTrackedTaskId()) return;
        try {
            if (scene.userId() != ActivityManager.getCurrentUser()
                    || !isNativeGameModeStillCurrent()) return;
            final ActivityTaskManager.RootTaskInfo task = getMatchingNativeGameTask(
                    scene.activity(), leafTaskId, scene.userId());
            if (task == null || !scene.matchesNativeSelection(task, getNativeGameMode(task))) {
                return;
            }
            final int uid = mContext.getPackageManager().getPackageUidAsUser(
                    scene.activity(), scene.userId());
            // A single update keeps the owner, physical rate and monotonic start time coherent.
            setSceneFpsSession(leafTaskId + ":" + uid + ":" + scene.refreshRate()
                    + ":" + System.nanoTime());
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            Slog.w(TAG, "Cannot resolve the native game FPS session", e);
        }
    }

    private static void setSceneFpsSession(String session) {
        try {
            if (!session.equals(SystemProperties.get(SCENE_FPS_SESSION_PROPERTY))) {
                SystemProperties.set(SCENE_FPS_SESSION_PROPERTY, session);
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "Cannot publish the native game FPS session", e);
        }
    }

    private static void logFrameMasterFailure(int event, int scene, boolean enable) {
        final String failure = event == BACKEND_FAILURE ? "backend failure" : "command rejected";
        Slog.w(TAG, "FrameMaster " + failure + " event=" + event + " scene=" + scene
                + " enabled=" + enable);
    }

    private static String quoteProfile(String profile) {
        return "\"" + profile + "\"";
    }

    private static final String MEMC_PACING_PROPERTY = "sys.athens.memc_pacing";

    /**
     * SurfaceFlinger presents once per vsync while this is set so the display stack retires the
     * same cadence as the stock MIUI stack (software FPS meters read the SDE measured_fps node).
     */
    private static void setMemcPacing(boolean enabled) {
        try {
            if (SystemProperties.getBoolean(MEMC_PACING_PROPERTY, false) != enabled) {
                SystemProperties.set(MEMC_PACING_PROPERTY, enabled ? "1" : "0");
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "Cannot update display enhancement pacing", e);
        }
    }

    private boolean send(int kind, boolean enabled, int refreshRate, String profile) {
        try {
            final IBinder service = getVerifiedService();
            if (kind == NATIVE_GAME && enabled && mHeldNativeGameModeId == 0) {
                return false;
            }
            if (service == null || !ensureCallback(service)) {
                return false;
            }
            final Parcel data = Parcel.obtain(service);
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(kind);
                data.writeInt(enabled ? 1 : 0);
                data.writeInt(refreshRate);
                data.writeString(quoteProfile(profile));
                data.writeString("null");
                final boolean sent = service.transact(IBinder.FIRST_CALL_TRANSACTION, data, null,
                        IBinder.FLAG_ONEWAY);
                if (sent && kind == NATIVE_GAME) mLastNativeGameCommand = SystemClock.uptimeMillis();
                Slog.i(TAG, "FrameMaster request scene=" + kind + " enabled=" + enabled
                        + " refreshRateHz=" + refreshRate + " sent=" + sent);
                return sent;
            } finally {
                data.recycle();
            }
        } catch (RemoteException | RuntimeException e) {
            if (mConnection != null && !mConnection.binder().isBinderAlive()) clearConnection();
            Slog.w(TAG, "Cannot submit the stock display enhancement request", e);
            return false;
        }
    }

    private static boolean matchesStock(IBinder service) throws RemoteException {
        final Parcel data = Parcel.obtain(service);
        final Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            if (!service.transact(IBinder.LAST_CALL_TRANSACTION, data, reply, 0)) return false;
            reply.readException();
            if (reply.readInt() != 1) return false;

            reply.setDataSize(0);
            reply.setDataPosition(0);
            if (!service.transact(IBinder.LAST_CALL_TRANSACTION - 1, data, reply, 0)) return false;
            reply.readException();
            return HASH.equals(reply.readString());
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static void readProfiles(String config, Pattern pattern, Map<String, String> profiles)
            throws JSONException {
        final JSONArray entries = new JSONObject(config).getJSONArray("mWhitePackageList");
        for (int index = 0; index < entries.length(); index++) {
            final String[] entry = entries.getString(index).split("#", -1);
            // Stock excludes Youku playback at 120 fps. Infinity has no equivalent FPS callback.
            if (entry.length == 2 && !entry[0].startsWith("com.youku.phone/")
                    && pattern.matcher(entry[1]).matches()) {
                profiles.putIfAbsent(entry[0], entry[1]);
            }
        }
    }
}

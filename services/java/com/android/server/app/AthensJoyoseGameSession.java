/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.app;

import static com.android.server.app.AthensJoyoseGameProfiles.MODE_SR;
import static com.android.server.app.AthensJoyoseGameProfiles.SR_DEFAULT_REFRESH_RATE;

import android.app.ActivityTaskManager;
import android.content.ComponentName;
import android.content.Context;
import android.os.FileUtils;
import android.os.Handler;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.UserHandle;
import android.os.SystemProperties;
import android.provider.Settings;
import android.util.Log;
import android.util.Slog;
import android.view.WindowManagerGlobal;
import android.window.ITaskFpsCallback;

import org.json.JSONException;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.Objects;

/** Tracks the actual foreground game's input rate and the board temperature on Athens. */
final class AthensJoyoseGameSession {
    static final String SETTING = "gamespace_athens_game_enhancement";
    static final String THERMAL_LIMIT_SETTING = "x7_thermal_limit_switch";
    private static final String TAG = "AthensGameEnhancement";
    private static final String PROFILES = "/product/etc/display/athens_joyose_game_profiles.json";
    private static final File BOARD_TEMPERATURE =
            new File("/sys/class/thermal/thermal_message/board_sensor_temp");
    private static final File THERMAL_SCENE = new File("/sys/class/thermal/thermal_message/sconfig");
    // SurfaceFlinger dispatches at most once per 500 ms. Don't reuse a stopped game's last FPS.
    private static final long FPS_EXPIRY_MS = 2000;
    private static final long FPS_DEPARTURE_CONFIRMATION_MS = 5000;
    private static final long TEMPERATURE_SAMPLE_MS = 2000;

    record GameProfile(String command, int targetHz) {}

    private final Context mContext;
    private final Handler mHandler;
    private final Runnable mReevaluate;
    private final AthensThermalModeSink mThermalSink;
    private final AthensJoyoseGameProfiles mProfiles;
    private final AthensGameThermalPolicy mThermalPolicy;
    private final Runnable mExpireFps = this::expireFps;
    private final Runnable mPollStandaloneSrTemperature = this::pollStandaloneSrTemperature;
    private ITaskFpsCallback mCallback;
    private int mTaskId = ActivityTaskManager.INVALID_TASK_ID;
    private int mUserId;
    private String mPackage;
    private int mMode;
    private int mPanelHz;
    private float mFps = Float.NaN;
    private long mFpsObservedAt;
    private long mFpsDepartureSince = -1;
    private float mTemperature = Float.NaN;
    private boolean mTgame;
    private long mNextTemperatureSample;
    private AthensJoyoseGameProfiles.Selection mSelection;
    private boolean mPreparationRequested;

    AthensJoyoseGameSession(Context context, Handler handler, Runnable reevaluate,
            AthensThermalModeSink thermalSink) {
        mContext = context;
        mHandler = handler;
        mReevaluate = reevaluate;
        mThermalSink = thermalSink;
        AthensJoyoseGameProfiles profiles = null;
        try (FileInputStream stream = new FileInputStream(PROFILES)) {
            profiles = AthensJoyoseGameProfiles.load(stream);
        } catch (IOException | JSONException | RuntimeException e) {
            Slog.w(TAG, "Cannot read the Athens game display profiles", e);
        }
        mProfiles = profiles;
        mThermalPolicy = profiles != null
                && SystemProperties.getBoolean("ro.config.infinity.athens_thermal_scene", false)
                ? AthensGameThermalPolicy.load() : null;
    }

    boolean supportsPackage(String pkg, int mode) {
        return mProfiles != null && mProfiles.supportsPackage(pkg, mode);
    }

    boolean hasTargetRefreshRate(String pkg, int mode, int targetHz) {
        return mProfiles != null && mProfiles.hasTargetRefreshRate(pkg, mode, targetHz);
    }

    boolean hasProfiles() {
        return mProfiles != null;
    }

    String getMiVkProfile() {
        return mProfiles == null ? null : mProfiles.getMiVkProfile();
    }

    GameProfile evaluate(ActivityTaskManager.RootTaskInfo task, int panelHz, int mode) {
        if (!updateSession(task, panelHz, mode)) return null;
        mPreparationRequested = false;
        refreshSelection();
        return profileFor(mSelection);
    }

    /** Checks the 60 Hz profile without selecting it or requesting its thermal mode. */
    boolean canPrepareStandaloneSr(ActivityTaskManager.RootTaskInfo task, int currentPanelHz) {
        if (!updateSession(task, currentPanelHz, MODE_SR)) return false;
        mPreparationRequested = true;
        return selectAtPanelRate(SR_DEFAULT_REFRESH_RATE) != null;
    }

    private static GameProfile profileFor(AthensJoyoseGameProfiles.Selection selection) {
        return selection == null ? null
                : new GameProfile(selection.command(), selection.targetRefreshRate());
    }

    private boolean updateSession(ActivityTaskManager.RootTaskInfo task, int panelHz, int mode) {
        if (task == null || task.topActivity == null || panelHz <= 0) {
            clear();
            return false;
        }
        final String pkg = task.topActivity.getPackageName();
        final int taskId = foregroundLeaf(task, pkg);
        if (!supportsPackage(pkg, mode) || taskId < 0
                || Settings.Global.getInt(mContext.getContentResolver(), THERMAL_LIMIT_SETTING, 0)
                        != 0) {
            clear();
            return false;
        }
        if (taskId != mTaskId || task.userId != mUserId || !pkg.equals(mPackage)
                || mode != mMode) {
            clear();
            mTaskId = taskId;
            mUserId = task.userId;
            mPackage = pkg;
            mMode = mode;
            if (mode == MODE_SR) {
                mHandler.postDelayed(mPollStandaloneSrTemperature, TEMPERATURE_SAMPLE_MS);
            } else if (!registerTaskFpsCallback(taskId)) {
                clear();
                return false;
            }
        }
        if (panelHz != mPanelHz) {
            // A confirmed physical mode change keeps the same task's sensor sample, but the
            // previous timing cannot grant thermal or cadence hysteresis to the new mode.
            mPanelHz = panelHz;
            mSelection = null;
            mFpsDepartureSince = -1;
        }
        return true;
    }

    private boolean registerTaskFpsCallback(int taskId) {
        final ITaskFpsCallback callback = new ITaskFpsCallback.Stub() {
            @Override
            public void onFpsReported(float fps) {
                // SurfaceFlinger reports zero when it cannot calculate a frame rate.
                // Leave the last valid sample on its original expiration schedule.
                if (!Float.isFinite(fps) || fps <= 0) return;
                final long observedAt = SystemClock.uptimeMillis();
                mHandler.post(() -> {
                    if (mCallback != this) return;
                    if (observedAt < mFpsObservedAt) return;
                    mFps = fps;
                    mFpsObservedAt = observedAt;
                    final long now = SystemClock.uptimeMillis();
                    long nextExpiration = FPS_EXPIRY_MS - (now - observedAt);
                    if (mSelection != null && mSelection.isTolerableFpsDeparture(fps)) {
                        if (mFpsDepartureSince < 0) {
                            mFpsDepartureSince = observedAt;
                        }
                        final long remaining = FPS_DEPARTURE_CONFIRMATION_MS
                                - (now - mFpsDepartureSince);
                        if (remaining > 0) {
                            nextExpiration = Math.min(nextExpiration, remaining);
                        }
                    } else {
                        mFpsDepartureSince = -1;
                    }
                    mHandler.removeCallbacks(mExpireFps);
                    mHandler.postDelayed(mExpireFps, Math.max(0, nextExpiration));
                    reportSelectionUpdate();
                });
            }
        };
        try {
            WindowManagerGlobal.getWindowManagerService().registerTaskFpsCallback(taskId,
                    callback);
            mCallback = callback;
            return true;
        } catch (RemoteException | RuntimeException e) {
            // A task may disappear between the foreground query and listener registration.
            return false;
        }
    }

    int getTrackedTaskId() {
        return mTaskId;
    }

    static int foregroundLeaf(ActivityTaskManager.RootTaskInfo task, String pkg) {
        // RootWindowContainer fills these arrays from bottom to top. A root can own many apps.
        if (task.childTaskIds == null || task.childTaskIds.length == 0) return task.taskId;
        final int top = task.childTaskIds.length - 1;
        if (task.childTaskNames == null || task.childTaskUserIds == null
                || task.childTaskNames.length <= top || task.childTaskUserIds.length <= top
                || task.childTaskUserIds[top] != task.userId) {
            return ActivityTaskManager.INVALID_TASK_ID;
        }
        final String name = task.childTaskNames[top];
        final ComponentName component = name == null ? null
                : ComponentName.unflattenFromString(name);
        return pkg.equals(component == null ? name : component.getPackageName())
                ? task.childTaskIds[top] : ActivityTaskManager.INVALID_TASK_ID;
    }

    private AthensJoyoseGameProfiles.Selection selectAtPanelRate(int panelHz) {
        final long now = SystemClock.uptimeMillis();
        if (mMode != MODE_SR && !hasFreshFps(now)) return null;
        if (now >= mNextTemperatureSample) {
            mNextTemperatureSample = now + TEMPERATURE_SAMPLE_MS;
            final int milliC = readThermalNode(BOARD_TEMPERATURE);
            mTemperature = milliC > 0 && milliC <= 150_000 ? milliC / 1000f : Float.NaN;
            final int scene = readThermalNode(THERMAL_SCENE);
            // Stock Joyose selects TGAME from PowerKeeper's performance switch. The
            // confirmed scene can vary by the current game's stock foreground group.
            mTgame = mThermalPolicy == null ? scene == 18
                    : mThermalPolicy.matchesPerformanceScene(mPackage, scene);
        }
        // Confirm a sustained departure before releasing a selected MEMC profile.
        final boolean allowBriefDeparture = mFpsDepartureSince >= 0
                && now - mFpsDepartureSince < FPS_DEPARTURE_CONFIRMATION_MS;
        return mProfiles.select(mPackage, mMode, mFps, panelHz, mTemperature, mTgame,
                panelHz == mPanelHz ? mSelection : null, allowBriefDeparture);
    }

    private boolean refreshSelection() {
        final AthensJoyoseGameProfiles.Selection selected = selectAtPanelRate(mPanelHz);
        final boolean changed = !Objects.equals(selected, mSelection);
        mSelection = selected;
        if (changed && mThermalSink != null && mPackage != null
                && mTaskId != ActivityTaskManager.INVALID_TASK_ID) {
            mThermalSink.setThermalMode(mPackage, mTaskId, mUserId, selected != null);
        }
        if (changed && Log.isLoggable(TAG, Log.DEBUG)) {
            Slog.d(TAG, "Profile matched=" + (selected != null) + " mode=" + mMode
                    + " taskFps=" + mFps + " panelHz=" + mPanelHz + " boardC=" + mTemperature);
        }
        return changed;
    }

    private boolean hasFreshFps(long now) {
        return mCallback != null && Float.isFinite(mFps) && mFps > 0
                && now - mFpsObservedAt < FPS_EXPIRY_MS;
    }

    private void pollStandaloneSrTemperature() {
        // LDSR does not depend on game cadence. Keep checking the board while it is idle.
        mNextTemperatureSample = 0;
        mHandler.postDelayed(mPollStandaloneSrTemperature, TEMPERATURE_SAMPLE_MS);
        reportSelectionUpdate();
    }

    private void reportSelectionUpdate() {
        if (mPreparationRequested || refreshSelection()) {
            mReevaluate.run();
        }
    }

    private static int readThermalNode(File node) {
        try {
            return Integer.parseInt(FileUtils.readTextFile(node, 32, null).trim());
        } catch (IOException | NumberFormatException e) {
            return -1;
        }
    }

    private void expireFps() {
        final long remaining = FPS_EXPIRY_MS - (SystemClock.uptimeMillis() - mFpsObservedAt);
        if (remaining > 0) {
            // The departure grace period can end while the latest FPS sample is still valid.
            mHandler.postDelayed(mExpireFps, remaining);
        } else {
            mFps = Float.NaN;
            mFpsDepartureSince = -1;
        }
        reportSelectionUpdate();
    }

    void clear() {
        if (mThermalSink != null && mPackage != null
                && mTaskId != ActivityTaskManager.INVALID_TASK_ID) {
            mThermalSink.setThermalMode(mPackage, mTaskId, mUserId, false);
        }
        final ITaskFpsCallback callback = mCallback;
        mCallback = null;
        mHandler.removeCallbacks(mExpireFps);
        mHandler.removeCallbacks(mPollStandaloneSrTemperature);
        mTaskId = ActivityTaskManager.INVALID_TASK_ID;
        mPackage = null;
        mFps = Float.NaN;
        mFpsObservedAt = 0;
        mFpsDepartureSince = -1;
        mSelection = null;
        mPreparationRequested = false;
        mNextTemperatureSample = 0;
        if (callback != null) {
            try {
                WindowManagerGlobal.getWindowManagerService().unregisterTaskFpsCallback(callback);
            } catch (RemoteException | RuntimeException e) {
                Slog.w(TAG, "Cannot unregister the game task FPS listener", e);
            }
        }
    }

    int resetRefreshRate(int previousTargetHz) {
        final int preferred = Math.round(Settings.System.getFloatForUser(
                mContext.getContentResolver(), Settings.System.PEAK_REFRESH_RATE, 120f,
                UserHandle.USER_CURRENT));
        final int rate = preferred > 0 && preferred <= 185 ? preferred : 120;
        return rate == 60 ? 60 : Math.max(previousTargetHz, rate);
    }
}

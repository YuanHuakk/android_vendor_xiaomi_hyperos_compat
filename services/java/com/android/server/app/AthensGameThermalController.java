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
import static vendor.infinityx.athens.thermal.IAthensGameThermal.MODE_BALANCED;
import static vendor.infinityx.athens.thermal.IAthensGameThermal.MODE_PERFORMANCE;
import static vendor.infinityx.athens.thermal.IAthensGameThermal.MODE_UNCONFIRMED;
import static vendor.infinityx.athens.thermal.IAthensGameThermal.VERSION_WITH_PERFORMANCE_SCENE;

import android.annotation.Nullable;
import android.app.ActivityTaskManager;
import android.app.KeyguardManager;
import android.app.TaskStackListener;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Process;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.telephony.TelephonyManager;
import android.util.Slog;
import android.view.Display;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import vendor.infinityx.athens.thermal.IAthensGameThermal;
import vendor.infinityx.athens.thermal.ThermalGameScope;

/** Owns the current stock sidebar thermal lease and publishes only witnessed node state. */
final class AthensGameThermalController {
    private static final String TAG = "AthensGameThermal";
    private static final String SERVICE = IAthensGameThermal.DESCRIPTOR + "/default";

    // The vendor lease is five seconds on CLOCK_BOOTTIME. Publish a shorter lower bound
    // starting when IO began, including time lost in transit.
    private static final long IO_TIMEOUT_MS = 1_000;
    private static final long OBSERVATION_MS = 3_000;
    private static final long RENEW_AFTER_MS = 1_500;
    private static final long PROBE_INTERVAL_MS = 2_000;

    private final Context mContext;
    private final AthensStockGameSelection mStockSelection;
    private final AthensGameThermalPolicy mThermalPolicy;
    private final Handler mHandler;
    private final DisplayManager mDisplay;
    private final PowerManager mPower;
    private final KeyguardManager mKeyguard;
    private final AthensGameThermalCallGate mCallGate;
    private final ExecutorService mVendorIo = Executors.newSingleThreadExecutor(
            runnable -> new Thread(runnable, "AthensGameThermalVendor"));
    private final Runnable mRenew = this::renew;

    private record Scope(String packageName, int taskId, int userId, int packageUid, int rootId,
            boolean requiresStockSelection, int performanceScene) {
        ThermalGameScope toVendor() {
            final ThermalGameScope scope = new ThermalGameScope();
            scope.packageName = packageName;
            scope.leafTaskId = taskId;
            scope.userId = userId;
            scope.packageUid = packageUid;
            scope.performanceScene = performanceScene;
            return scope;
        }
    }

    private enum Operation { ACQUIRE, RENEW, RELEASE, READ }

    private record Request(Scope scope, int mode, int callerUid, long queuedAt) { }

    private record Lease(Scope scope, long epoch, IAthensGameThermal vendor, long token,
            int callerUid) { }

    private record Work(Operation op, Scope scope, long epoch, @Nullable Lease lease,
            int callerUid, long queuedAt) { }

    private record Observation(Scope scope, long epoch, int mode, long validUntil) { }

    // State transitions belong to mHandler. Epoch is also read immediately before a
    // worker operation and observation is read without waiting from the GameManager Binder.
    private volatile long mEpoch;
    private volatile Observation mObservation;
    private Request mPending;
    private Work mInFlight;
    private Lease mLease;
    private long mNextProbeAt;

    @Nullable
    static AthensGameThermalController create(Context context, AthensStockGameSelection selection) {
        if (!"athens".equals(Build.DEVICE)
                || !SystemProperties.getBoolean("ro.config.infinity.athens_thermal_scene", false)
                || !ServiceManager.isDeclared(SERVICE)
                || context.getSystemService(DisplayManager.class) == null
                || context.getSystemService(PowerManager.class) == null
                || context.getSystemService(KeyguardManager.class) == null) return null;
        final AthensGameThermalPolicy policy = AthensGameThermalPolicy.load();
        if (policy == null) return null;
        final HandlerThread thread = new HandlerThread("AthensGameThermal",
                Process.THREAD_PRIORITY_BACKGROUND);
        thread.start();
        final AthensGameThermalController controller =
                new AthensGameThermalController(context, selection, policy, thread.getThreadHandler());
        controller.mHandler.post(controller::register);
        return controller;
    }

    private AthensGameThermalController(Context context, AthensStockGameSelection selection,
            AthensGameThermalPolicy policy, Handler handler) {
        mContext = context;
        mStockSelection = selection;
        mThermalPolicy = policy;
        mHandler = handler;
        mDisplay = context.getSystemService(DisplayManager.class);
        mPower = context.getSystemService(PowerManager.class);
        mKeyguard = context.getSystemService(KeyguardManager.class);
        mCallGate = new AthensGameThermalCallGate(context);
    }

    static boolean isSelectableMode(int mode) {
        return mode == MODE_PERFORMANCE || mode == MODE_BALANCED;
    }

    int getMode(String packageName, int taskId, int userId, int callerUid) {
        final Scope scope = currentScope(packageName, taskId, userId);
        if (scope == null) return MODE_UNCONFIRMED;
        final Observation observation = mObservation;
        final long now = SystemClock.elapsedRealtime();
        if (observation != null && observation.epoch == mEpoch
                && scope.equals(observation.scope)
                && now < observation.validUntil && mCallGate.isOrdinary()) {
            return observation.mode;
        }
        mHandler.post(() -> probe(scope, callerUid));
        return MODE_UNCONFIRMED;
    }

    void setMode(String packageName, int taskId, int userId, int callerUid, int mode) {
        final long queuedAt = SystemClock.elapsedRealtime();
        mHandler.post(() -> {
            final Scope scope = currentScope(packageName, taskId, userId);
            if (scope == null || expired(queuedAt)) return;
            if (mode == MODE_PERFORMANCE
                    && ((mLease != null && mLease.epoch == mEpoch && mLease.scope.equals(scope))
                            || (mInFlight != null && mInFlight.epoch == mEpoch
                                    && mInFlight.op == Operation.ACQUIRE
                                    && mInFlight.scope.equals(scope)))) {
                return;
            }
            if (mPending != null && mPending.mode == mode && mPending.scope.equals(scope)) return;
            if (mode == MODE_BALANCED && mInFlight != null && mInFlight.epoch == mEpoch
                    && mInFlight.op == Operation.READ && mInFlight.scope.equals(scope)) return;
            invalidate();
            mPending = new Request(scope, mode, callerUid, queuedAt);
            drive();
        });
    }

    void onUserChanged(int userId) {
        mHandler.post(() -> {
            final Scope scope = trackedScope();
            if (scope != null && scope.userId == userId) revoke();
        });
    }

    void onUserSwitching() {
        mHandler.post(this::revoke);
    }

    private void revoke() {
        invalidate();
        drive();
    }

    private void register() {
        ActivityTaskManager.getInstance().registerTaskStackListener(new TaskStackListener() {
            @Override
            public void onTaskStackChanged() {
                mHandler.post(AthensGameThermalController.this::recheck);
            }

            @Override
            public void onTaskFocusChanged(int taskId, boolean focused) {
                mHandler.post(() -> {
                    final Scope scope = trackedScope();
                    if (!focused && scope != null
                            && (taskId == scope.taskId || taskId == scope.rootId)) {
                        revoke();
                    } else {
                        recheck();
                    }
                });
            }
        });
        final IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_USER_SWITCHED);
        filter.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        mContext.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                revoke();
            }
        }, filter, null, mHandler, Context.RECEIVER_NOT_EXPORTED);
        mContext.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (!TelephonyManager.ACTION_PHONE_STATE_CHANGED.equals(intent.getAction())) return;
                mCallGate.onPhoneStateChanged(intent.getStringExtra(TelephonyManager.EXTRA_STATE));
                if (!mCallGate.isOrdinary()) revoke();
            }
        }, new IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED), null, mHandler,
                Context.RECEIVER_EXPORTED);
        mPower.addThermalStatusListener(mHandler::post, status -> {
            if (status >= PowerManager.THERMAL_STATUS_MODERATE) revoke();
        });
        mKeyguard.addKeyguardLockedStateListener(mHandler::post, locked -> {
            if (locked) revoke();
        });
        mDisplay.registerDisplayListener(new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayAdded(int id) { }

            @Override
            public void onDisplayRemoved(int id) {
                if (id == DEFAULT_DISPLAY) recheck();
            }

            @Override
            public void onDisplayChanged(int id) {
                if (id == DEFAULT_DISPLAY) recheck();
            }
        }, mHandler);
    }

    @Nullable
    private Scope currentScope(String pkg, int taskId, int userId) {
        final int performanceScene = mThermalPolicy.performanceScene(pkg);
        if (performanceScene == MODE_UNCONFIRMED) return null;
        try {
            final Display display = mDisplay.getDisplay(DEFAULT_DISPLAY);
            final ActivityTaskManager.RootTaskInfo task =
                    AthensGameHdrController.getEligibleTask(display, mPower, mKeyguard);
            if (task == null || task.userId != userId || !pkg.equals(task.topActivity.getPackageName())
                    || AthensJoyoseGameSession.foregroundLeaf(task, pkg) != taskId) {
                return null;
            }
            final ApplicationInfo app = mContext.getPackageManager().getApplicationInfoAsUser(
                    pkg, PackageManager.ApplicationInfoFlags.of(0), userId);
            if (UserHandle.getUserId(app.uid) != userId) return null;
            final boolean isGame = app.category == ApplicationInfo.CATEGORY_GAME
                    || (app.flags & ApplicationInfo.FLAG_IS_GAME) != 0;
            final boolean requiresStockSelection = !isGame || !mThermalPolicy.isStockPackage(pkg);
            return new Scope(pkg, taskId, userId, app.uid, task.taskId,
                    requiresStockSelection, performanceScene);
        } catch (PackageManager.NameNotFoundException | RuntimeException failure) {
            return null;
        }
    }

    private boolean isCurrent(Scope scope) {
        return scope.equals(currentScope(scope.packageName, scope.taskId, scope.userId));
    }

    @Nullable
    private Scope trackedScope() {
        if (mPending != null) return mPending.scope;
        if (mLease != null && mLease.epoch == mEpoch) return mLease.scope;
        if (mInFlight != null && mInFlight.epoch == mEpoch) return mInFlight.scope;
        return mObservation == null ? null : mObservation.scope;
    }

    private void invalidate() {
        ++mEpoch;
        mPending = null;
        mObservation = null;
        mHandler.removeCallbacks(mRenew);
    }

    private void recheck() {
        final Scope scope = trackedScope();
        if (scope != null && !isCurrent(scope)) revoke();
    }

    private void probe(Scope scope, int callerUid) {
        final long now = SystemClock.elapsedRealtime();
        if (mPending != null || mLease != null || mInFlight != null || now < mNextProbeAt
                || !isCurrent(scope)) {
            return;
        }
        if (mObservation != null && scope.equals(mObservation.scope)
                && now < mObservation.validUntil) return;
        mNextProbeAt = now + PROBE_INTERVAL_MS;
        mPending = new Request(scope, MODE_BALANCED, callerUid, now);
        drive();
    }

    private static boolean expired(long began) {
        return SystemClock.elapsedRealtime() - began >= IO_TIMEOUT_MS;
    }

    private void drive() {
        if (mInFlight != null) return;
        if (mLease != null && mLease.epoch != mEpoch) {
            final Lease stale = mLease;
            mLease = null;
            issue(new Work(Operation.RELEASE, stale.scope, stale.epoch, stale, 0,
                    SystemClock.elapsedRealtime()));
            return;
        }
        final Request pending = mPending;
        mPending = null;
        if (pending == null || expired(pending.queuedAt) || !isCurrent(pending.scope)) return;
        final Operation op = pending.mode == MODE_PERFORMANCE ? Operation.ACQUIRE : Operation.READ;
        issue(new Work(op, pending.scope, mEpoch, null, pending.callerUid, pending.queuedAt));
    }

    private void renew() {
        if (mLease == null || mLease.epoch != mEpoch) return;
        if (!isCurrent(mLease.scope) || mObservation == null
                || SystemClock.elapsedRealtime() >= mObservation.validUntil) {
            revoke();
        } else if (mInFlight == null) {
            issue(new Work(Operation.RENEW, mLease.scope, mEpoch, mLease, mLease.callerUid,
                    SystemClock.elapsedRealtime()));
        }
    }

    private void issue(Work work) {
        mInFlight = work;
        mHandler.postDelayed(() -> {
            if (mInFlight == work && work.epoch == mEpoch) invalidate();
        }, IO_TIMEOUT_MS);
        mVendorIo.execute(() -> doWork(work));
    }

    private void doWork(Work work) {
        Lease acquired = null;
        int mode = MODE_UNCONFIRMED;
        long started = SystemClock.elapsedRealtime();
        try {
            if (work.op == Operation.RELEASE) {
                work.lease.vendor.release(work.lease.token, work.scope.toVendor());
            } else if (work.epoch == mEpoch && !expired(work.queuedAt) && isCurrent(work.scope)
                    && (!work.scope.requiresStockSelection
                            || mStockSelection.isSelected(work.scope.packageName, work.scope.userId,
                                    work.callerUid))
                    && mCallGate.refresh()) {
                final IAthensGameThermal vendor = work.lease == null ? findVendor() : work.lease.vendor;
                if (vendor != null
                        && (work.scope.performanceScene == MODE_PERFORMANCE
                                || vendor.getInterfaceVersion() >= VERSION_WITH_PERFORMANCE_SCENE)
                        && work.epoch == mEpoch && !expired(work.queuedAt)
                        && isCurrent(work.scope) && mCallGate.isOrdinary()) {
                    final ThermalGameScope scope = work.scope.toVendor();
                    started = SystemClock.elapsedRealtime();
                    switch (work.op) {
                        case ACQUIRE -> {
                            final long token = vendor.acquire(scope);
                            if (token > 0) {
                                acquired = new Lease(work.scope, work.epoch, vendor, token,
                                        work.callerUid);
                                if (vendor.getMode(scope) == MODE_PERFORMANCE) {
                                    mode = MODE_PERFORMANCE;
                                }
                            }
                        }
                        case RENEW -> {
                            if (vendor.renew(work.lease.token, scope)
                                    && vendor.getMode(scope) == MODE_PERFORMANCE) {
                                mode = MODE_PERFORMANCE;
                            }
                        }
                        case READ -> {
                            if (vendor.getMode(scope) == MODE_BALANCED) mode = MODE_BALANCED;
                        }
                        default -> throw new IllegalStateException("Unexpected lease operation");
                    }
                }
            }
        } catch (RemoteException | RuntimeException unavailable) {
            Slog.w(TAG, "Thermal lease operation failed: " + work.op, unavailable);
        }
        final Lease granted = acquired;
        final int result = mode;
        final long sampleStarted = started;
        mHandler.post(() -> finish(work, granted, result, sampleStarted));
    }

    @Nullable
    private static IAthensGameThermal findVendor() {
        final IBinder binder = ServiceManager.checkService(SERVICE);
        return binder == null ? null : IAthensGameThermal.Stub.asInterface(binder);
    }

    private void finish(Work work, @Nullable Lease granted, int result, long sampleStarted) {
        mInFlight = null;
        if (granted != null) mLease = granted;
        if (work.op != Operation.RELEASE && work.epoch == mEpoch) {
            if (result == MODE_UNCONFIRMED || expired(work.queuedAt) || !isCurrent(work.scope)
                    || !mCallGate.isOrdinary()) {
                invalidate();
            } else {
                mObservation = new Observation(work.scope, work.epoch, result,
                        sampleStarted + OBSERVATION_MS);
                if (result == MODE_PERFORMANCE) {
                    mHandler.postDelayed(mRenew, Math.max(0, sampleStarted + RENEW_AFTER_MS
                            - SystemClock.elapsedRealtime()));
                }
            }
        }
        drive();
    }
}

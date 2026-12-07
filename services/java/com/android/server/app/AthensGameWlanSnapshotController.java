// SPDX-License-Identifier: Apache-2.0

package com.android.server.app;

import android.annotation.Nullable;
import android.app.ActivityTaskManager;
import android.app.TaskStackListener;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;

import com.android.server.LocalServices;
import com.android.server.app.AthensGameWlanReadback.Observation;
import com.android.server.wm.ActivityTaskManagerInternal;
import com.android.server.wm.ActivityTaskManagerInternal.AthensGameWlanScope;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Publishes short-lived readback scoped to the same sidebar process and leaf task. */
final class AthensGameWlanSnapshotController {
    private static final long IDLE_MS = 3_000;
    private static final long SNAPSHOT_MS = 1_000;
    private static final long RETRY_MS = 250;
    private static final long REFRESH_MS = 750;

    private record Request(String packageName, int leafTaskId, int userId, int callerPid,
            int callerUid) { }
    private record Target(Request request, AthensGameWlanScope scope) { }
    private record Snapshot(Observation observation, long expiresAt) { }

    private final Handler mHandler;
    private final ActivityTaskManagerInternal mAtm;
    private final AthensStockGameSelection mSelection;
    private final ThreadPoolExecutor mWorker = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> new Thread(task, "AthensWlanSnapshot"));
    private final AthensGameWlanReadback mReadback;
    private final Runnable mStop = this::stop;
    private final Runnable mPrefetch = this::prefetch;
    @Nullable private Target mTarget;
    @Nullable private Snapshot mSnapshot;
    private boolean mSampling;

    @Nullable
    static AthensGameWlanSnapshotController create(Context context, Handler handler,
            AthensStockGameSelection selection) {
        final ActivityTaskManagerInternal atm = LocalServices.getService(
                ActivityTaskManagerInternal.class);
        final ConnectivityManager connectivity = context.getSystemService(ConnectivityManager.class);
        final WifiManager wifi = context.getSystemService(WifiManager.class);
        if (atm == null || connectivity == null || wifi == null) {
            return null;
        }
        final AthensGameWlanSnapshotController controller = new AthensGameWlanSnapshotController(
                handler, atm, selection, connectivity, wifi);
        try {
            ActivityTaskManager.getInstance().registerTaskStackListener(controller.mTasks);
            return controller;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private AthensGameWlanSnapshotController(Handler handler, ActivityTaskManagerInternal atm,
            AthensStockGameSelection selection, ConnectivityManager connectivity, WifiManager wifi) {
        mHandler = handler;
        mAtm = atm;
        mSelection = selection;
        mReadback = new AthensGameWlanReadback(connectivity, wifi, handler, mWorker);
    }

    private final TaskStackListener mTasks = new TaskStackListener() {
        @Override
        public void onTaskStackChanged() {
            mHandler.post(AthensGameWlanSnapshotController.this::revalidate);
        }

        @Override
        public void onTaskFocusChanged(int taskId, boolean focused) {
            mHandler.post(() -> {
                if (!focused && mTarget != null && (mTarget.request.leafTaskId == taskId
                        || mTarget.scope.rootTaskId() == taskId)) {
                    stop();
                } else {
                    revalidate();
                }
            });
        }
    };

    @Nullable
    Bundle getSnapshot(String packageName, int leafTaskId, int userId, int callerPid, int callerUid) {
        revalidate();
        final Request request = new Request(packageName, leafTaskId, userId, callerPid, callerUid);
        final AthensGameWlanScope scope = currentScope(request);
        if (scope == null) {
            return null;
        }
        final Target target = new Target(request, scope);
        if (!target.equals(mTarget)) {
            stop();
            mTarget = target;
            schedulePrefetch(0);
        }
        mHandler.removeCallbacks(mStop);
        mHandler.postDelayed(mStop, IDLE_MS);
        final long now = SystemClock.elapsedRealtime();
        final Snapshot snapshot = mSnapshot;
        if (snapshot != null && now < snapshot.expiresAt && mReadback.isCurrent(snapshot.observation)) {
            return toBundle(snapshot.observation);
        }
        return null;
    }

    private void schedulePrefetch(long delayMillis) {
        mHandler.removeCallbacks(mPrefetch);
        mHandler.postDelayed(mPrefetch, delayMillis);
    }

    private void prefetch() {
        revalidate();
        if (mTarget == null || mSampling) {
            return;
        }
        if (mSnapshot != null && !mReadback.isCurrent(mSnapshot.observation)) {
            stop();
            return;
        }
        mSampling = true;
        authorizeAndRead(mTarget);
    }

    private void authorizeAndRead(Target target) {
        if (target.scope.declaredGame()) {
            read(target, true);
            return;
        }
        try {
            mWorker.execute(() -> {
                final boolean selected = mSelection.isSelected(target.request.packageName,
                        target.request.userId, target.request.callerUid);
                mHandler.post(() -> read(target, selected));
            });
        } catch (RejectedExecutionException busy) {
            mSampling = false;
            schedulePrefetch(RETRY_MS);
        }
    }

    private void read(Target target, boolean selected) {
        if (mTarget != target) {
            return;
        }
        if (!selected || !target.scope.equals(currentScope(target.request))
                || !mReadback.trackGameUid(target.scope.uid())) {
            stop();
            return;
        }
        mReadback.read(observation -> {
            if (mTarget != target) {
                return;
            }
            mSampling = false;
            if (!target.scope.equals(currentScope(target.request))
                    || (mSnapshot != null && !mReadback.isCurrent(mSnapshot.observation))) {
                stop();
                return;
            }
            if (observation != null && observation.gameUid() == target.scope.uid()) {
                mSnapshot = new Snapshot(observation, SystemClock.elapsedRealtime() + SNAPSHOT_MS);
                schedulePrefetch(REFRESH_MS);
            } else {
                mSnapshot = null;
                schedulePrefetch(RETRY_MS);
            }
        });
    }

    @Nullable
    private AthensGameWlanScope currentScope(Request request) {
        return mAtm.getAthensGameWlanScope(request.callerPid, request.callerUid,
                request.packageName, request.leafTaskId, request.userId);
    }

    private void revalidate() {
        if (mTarget != null && !mTarget.scope.equals(currentScope(mTarget.request))) {
            stop();
        }
    }

    private void stop() {
        mHandler.removeCallbacks(mStop);
        mHandler.removeCallbacks(mPrefetch);
        mTarget = null;
        mSnapshot = null;
        mSampling = false;
        mReadback.stopTracking();
    }

    @Nullable
    private static Bundle toBundle(Observation observation) {
        final Bundle bundle = new Bundle(3);
        final int dbm = observation.roamTriggerDbm();
        if (dbm >= -100 && dbm <= -50) {
            bundle.putInt("roam_trigger_dbm", dbm);
        }
        final int latency = observation.driverLatencyLevel();
        if (latency >= 1 && latency <= 4) {
            bundle.putInt("driver_latency_level", latency);
        }
        if (bundle.isEmpty()) {
            return null;
        }
        bundle.putBoolean("network_validated", observation.networkValidated());
        return bundle;
    }
}

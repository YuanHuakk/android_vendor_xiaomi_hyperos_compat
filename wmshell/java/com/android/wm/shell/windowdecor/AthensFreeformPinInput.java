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

package com.android.wm.shell.windowdecor;

import static android.app.TaskInfo.ATHENS_FREEFORM_PIN_LEFT;
import static android.app.TaskInfo.ATHENS_FREEFORM_PIN_NONE;
import static android.app.TaskInfo.ATHENS_FREEFORM_PIN_RIGHT;
import static android.view.Display.DEFAULT_DISPLAY;
import static android.view.InputDevice.SOURCE_TOUCHSCREEN;
import static android.view.WindowManager.TRANSIT_TO_BACK;

import android.app.ActivityManager.RunningTaskInfo;
import android.graphics.Rect;
import android.util.Slog;
import android.view.MotionEvent;
import android.view.SurfaceControl;
import android.window.WindowContainerToken;
import android.window.WindowContainerTransaction;

import com.android.wm.shell.ShellTaskOrganizer;
import com.android.wm.shell.common.DisplayController;
import com.android.wm.shell.common.DisplayLayout;
import com.android.wm.shell.transition.Transitions;

/** Tracks a caption drag and submits a pin request for the same organized task. */
final class AthensFreeformPinInput {
    private static final String TAG = "AthensFreeformPin";

    private final DisplayController mDisplays;
    private final ShellTaskOrganizer mTaskOrganizer;
    private final Transitions mTransitions;
    private final AthensFreeformPinGesture mGesture = new AthensFreeformPinGesture();
    private WindowContainerToken mToken;
    private long mGeneration;
    private int mDeviceId;
    private int mRotation;
    private int mDisplayWidth;
    private int mDisplayHeight;
    private float mDensity;
    private boolean mSawDragMove;

    AthensFreeformPinInput(DisplayController displays, ShellTaskOrganizer taskOrganizer,
            Transitions transitions) {
        mDisplays = displays;
        mTaskOrganizer = taskOrganizer;
        mTransitions = transitions;
    }

    void observe(RunningTaskInfo task, MotionEvent event) {
        final int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            if (mToken != null && event.getDeviceId() != mDeviceId) {
                return;
            }
            cancel();
            if (!canPin(task, event)) {
                return;
            }
            final DisplayLayout layout = mDisplays.getDisplayLayout(task.displayId);
            if (layout == null) {
                return;
            }
            mRotation = layout.rotation();
            mDisplayWidth = layout.width();
            mDisplayHeight = layout.height();
            mDensity = layout.density();
            mDeviceId = event.getDeviceId();
            mToken = task.token;
            mGeneration = task.athensFreeformPinGeneration;
            mGesture.begin(event.getPointerId(0), event.getEventTime(),
                    event.getRawX(0), event.getRawY(0));
            return;
        }
        if (mToken == null || event.getDeviceId() != mDeviceId) {
            return;
        }
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN
                || !canPin(task, event) || !mToken.equals(task.token)
                || mGeneration != task.athensFreeformPinGeneration) {
            cancel();
            return;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            final int index = event.findPointerIndex(mGesture.getPointerId());
            if (index < 0) {
                cancel();
                return;
            }
            mGesture.record(event.getPointerId(index), event.getEventTime(),
                    event.getRawX(index), event.getRawY(index));
        }
    }

    void markDragMove() {
        mSawDragMove = mGesture.getPointerId() >= 0;
    }

    boolean finish(int taskId, MotionEvent event, SurfaceControl leash) {
        final RunningTaskInfo task = mTaskOrganizer.getRunningTaskInfo(taskId);
        if (!mSawDragMove || mToken == null || event.getActionMasked() != MotionEvent.ACTION_UP
                || event.getDeviceId() != mDeviceId || !canPin(task, event)
                || !mToken.equals(task.token) || mGeneration != task.athensFreeformPinGeneration) {
            cancel();
            return false;
        }
        final int index = event.findPointerIndex(mGesture.getPointerId());
        final DisplayLayout layout = mDisplays.getDisplayLayout(task.displayId);
        if (index < 0 || layout == null || layout.rotation() != mRotation
                || layout.width() != mDisplayWidth || layout.height() != mDisplayHeight
                || layout.density() != mDensity) {
            cancel();
            return false;
        }
        final Rect stable = new Rect();
        layout.getStableBounds(stable);
        final AthensFreeformPinGesture.Target target = mGesture.finish(event.getPointerId(index),
                event.getEventTime(), event.getRawX(index), event.getRawY(index),
                task.athensFreeformPinMini, layout.width(), layout.height(), layout.density(),
                stable.top, stable.bottom);
        cancel();
        if (target == null) {
            return false;
        }
        final int side = target.side == AthensFreeformPinGesture.SIDE_LEFT
                ? ATHENS_FREEFORM_PIN_LEFT : ATHENS_FREEFORM_PIN_RIGHT;
        final WindowContainerTransaction change = new WindowContainerTransaction()
                .setAthensFreeformPin(task.token, task.athensFreeformPinGeneration, side,
                        target.centerY);
        try {
            if (mTransitions.startTransition(TRANSIT_TO_BACK, change, null) == null) {
                return false;
            }
        } catch (IllegalArgumentException | SecurityException e) {
            Slog.d(TAG, "Task changed before it could be pinned: " + taskId, e);
            return false;
        }
        // Drag positioning may have shifted the live leash. Restore its committed position
        // while the organizer transition is queued, even if that request becomes stale.
        if (leash != null && leash.isValid() && task.positionInParent != null) {
            try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
                transaction.setPosition(leash, task.positionInParent.x, task.positionInParent.y)
                        .apply();
            } catch (IllegalArgumentException e) {
                Slog.d(TAG, "Task surface detached during pin: " + taskId, e);
            }
        }
        return true;
    }

    void cancel() {
        mGesture.cancel();
        mToken = null;
        mSawDragMove = false;
    }

    private static boolean canPin(RunningTaskInfo task, MotionEvent event) {
        return task != null && task.token != null && task.isFreeform() && task.isVisible
                && task.displayId == DEFAULT_DISPLAY && event.getDisplayId() == task.displayId
                && event.isFromSource(SOURCE_TOUCHSCREEN) && event.getPointerCount() == 1
                && !event.isSynthesizedTouchpadGesture() && task.supportsAthensFreeformPin
                && task.athensFreeformPinSide == ATHENS_FREEFORM_PIN_NONE;
    }
}

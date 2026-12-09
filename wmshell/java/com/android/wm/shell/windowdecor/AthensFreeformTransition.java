/*
 * Copyright (C) 2026 The Android Open Source Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.wm.shell.windowdecor;

import static android.app.TaskInfo.ATHENS_FREEFORM_PIN_LEFT;
import static android.app.TaskInfo.ATHENS_FREEFORM_PIN_NONE;
import static android.view.Display.DEFAULT_DISPLAY;
import static android.view.WindowManager.TRANSIT_CHANGE;
import static android.view.WindowManager.TRANSIT_CLOSE;
import static android.view.WindowManager.TRANSIT_OPEN;
import static android.view.WindowManager.TRANSIT_TO_BACK;
import static android.view.WindowManager.TRANSIT_TO_FRONT;

import static com.android.wm.shell.shared.TransitionUtil.getRootFor;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityManager.RunningTaskInfo;
import android.content.Context;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.IBinder;
import android.provider.Settings;
import android.util.ArrayMap;
import android.view.SurfaceControl;
import android.view.animation.PathInterpolator;
import android.window.TransitionInfo;
import android.window.TransitionRequestInfo;
import android.window.WindowContainerToken;

import com.android.wm.shell.ShellTaskOrganizer;
import com.android.wm.shell.transition.Transitions;

/** Translates and fades the real phone freeform surface without altering its scale or crop. */
public final class AthensFreeformTransition implements Transitions.TransitionHandler {
    private static final int EDGE_TRAVEL_DP = 96;
    private static final int OPEN_TRAVEL_DP = 16;
    private static final int CLOSE_TRAVEL_DP = 22;

    private enum Motion {
        OPEN, CLOSE, PIN, RESTORE
    }

    private final Context mContext;
    private final Motion mMotion;
    @Nullable private final WindowContainerToken mTaskToken;
    private final int mSide;
    @Nullable private final Rect mDragBounds;
    private final Runnable mRestoreIfPinRejected;
    private final ArrayMap<IBinder, ValueAnimator> mAnimations = new ArrayMap<>();

    private AthensFreeformTransition(Context context, Motion motion,
            @Nullable WindowContainerToken token, int side, @Nullable Rect dragBounds,
            Runnable restoreIfPinRejected) {
        mContext = context;
        mMotion = motion;
        mTaskToken = token;
        mSide = side;
        mDragBounds = dragBounds;
        mRestoreIfPinRejected = restoreIfPinRejected;
    }

    /** Handles organizer transitions marked by WM as a phone freeform opening. */
    public static AthensFreeformTransition open(Context context) {
        return new AthensFreeformTransition(context, Motion.OPEN, null, 0, null, () -> {});
    }

    static AthensFreeformTransition close(Context context, WindowContainerToken token) {
        return new AthensFreeformTransition(context, Motion.CLOSE, token, 0, null, () -> {});
    }

    static AthensFreeformTransition pin(Context context, RunningTaskInfo task, int side,
            Rect dragBounds, @Nullable SurfaceControl leash, ShellTaskOrganizer organizer) {
        final Runnable restoreIfRejected = () -> {
            final RunningTaskInfo current = organizer.getRunningTaskInfo(task.taskId);
            if (leash == null || !leash.isValid() || current == null || !current.isVisible
                    || !task.token.equals(current.token) || current.positionInParent == null
                    || current.athensFreeformPinGeneration != task.athensFreeformPinGeneration) {
                return;
            }
            try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
                transaction.setPosition(leash, current.positionInParent.x,
                        current.positionInParent.y).apply();
            }
        };
        return new AthensFreeformTransition(context, Motion.PIN, task.token, side,
                new Rect(dragBounds), restoreIfRejected);
    }

    static AthensFreeformTransition restore(Context context, WindowContainerToken token, int side) {
        return new AthensFreeformTransition(context, Motion.RESTORE, token, side, null, () -> {});
    }

    @Nullable
    private TransitionInfo.Change findChange(TransitionInfo info) {
        if (info.getRootCount() == 0) return null;
        if (mTaskToken != null) {
            final TransitionInfo.Change change = info.getChange(mTaskToken);
            return matches(change) ? change : null;
        }
        for (TransitionInfo.Change change : info.getChanges()) {
            if (matches(change)) return change;
        }
        return null;
    }

    private boolean matches(@Nullable TransitionInfo.Change change) {
        if (change == null || change.getParent() != null
                || change.getEndDisplayId() != DEFAULT_DISPLAY
                || change.getStartDisplayId() != DEFAULT_DISPLAY
                || change.getStartRotation() != change.getEndRotation()) {
            return false;
        }
        final RunningTaskInfo task = change.getTaskInfo();
        if (task == null || !task.isFreeform()) return false;
        final int mode = change.getMode();
        return switch (mMotion) {
            case OPEN -> change.getAthensNormalFreeformOpeningScale() < 1f
                    && (mode == TRANSIT_OPEN || mode == TRANSIT_TO_FRONT || mode == TRANSIT_CHANGE);
            case CLOSE -> mode == TRANSIT_CLOSE;
            case PIN -> mode == TRANSIT_TO_BACK && task.athensFreeformPinSide == mSide;
            case RESTORE -> (mode == TRANSIT_TO_FRONT || mode == TRANSIT_OPEN)
                    && task.athensFreeformPinSide == ATHENS_FREEFORM_PIN_NONE;
        };
    }

    @Override
    @Nullable
    public Transitions.RequestResult handleRequestOnly(@NonNull IBinder transition,
            @NonNull TransitionRequestInfo request) {
        // Only the ready transition contains the WM marker for an Athens opening.
        return null;
    }

    @Override
    public boolean startAnimation(IBinder transition, TransitionInfo info,
            SurfaceControl.Transaction startT, SurfaceControl.Transaction finishT,
            Transitions.TransitionFinishCallback finishCallback) {
        final TransitionInfo.Change change = findChange(info);
        if (change == null) {
            mRestoreIfPinRejected.run();
            return false;
        }
        final boolean entering = mMotion == Motion.OPEN || mMotion == Motion.RESTORE;
        final Point offset = getRootFor(change, info).getOffset();
        final Rect bounds = switch (mMotion) {
            case PIN -> mDragBounds;
            case CLOSE -> change.getStartAbsBounds();
            default -> change.getEndAbsBounds();
        };
        final float x = bounds.left - offset.x;
        final float y = bounds.top - offset.y;
        final float density = change.getTaskInfo().configuration.densityDpi / 160f;
        final float travelX = mMotion == Motion.PIN || mMotion == Motion.RESTORE
                ? EDGE_TRAVEL_DP * density * (mSide == ATHENS_FREEFORM_PIN_LEFT ? -1 : 1) : 0;
        final float travelY = switch (mMotion) {
            case OPEN -> OPEN_TRAVEL_DP * density;
            case CLOSE -> CLOSE_TRAVEL_DP * density;
            default -> 0f;
        };
        final long milliseconds = switch (mMotion) {
            case OPEN -> 225;
            case PIN, CLOSE -> 175;
            case RESTORE -> 260;
        };
        final SurfaceControl leash = change.getLeash();
        final float scale = Settings.Global.getFloat(mContext.getContentResolver(),
                Settings.Global.TRANSITION_ANIMATION_SCALE, 1f);

        if (!entering) finishT.hide(leash);
        finishT.setAlpha(leash, 1f);
        if (!ValueAnimator.areAnimatorsEnabled() || scale <= 0f) {
            if (entering) startT.show(leash).setPosition(leash, x, y).setAlpha(leash, 1f);
            else startT.hide(leash);
            startT.apply();
            finishCallback.onTransitionFinished(null);
            return true;
        }

        final float startOffset = entering ? 1f : 0f;
        startT.show(leash).setPosition(leash, x + travelX * startOffset, y + travelY * startOffset)
                .setAlpha(leash, entering ? 0f : 1f).apply();
        final SurfaceControl.Transaction frame = new SurfaceControl.Transaction();
        final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        mAnimations.put(transition, animator);
        animator.setDuration(Math.max(1L, Math.round(milliseconds * scale)));
        animator.overrideDurationScale(1f);
        animator.setInterpolator(entering ? new PathInterpolator(0.2f, 0f, 0f, 1f)
                : new PathInterpolator(0.3f, 0f, 0.85f, 1f));
        animator.addUpdateListener(animation -> {
            final float progress = animation.getAnimatedFraction();
            final float distance = entering ? 1f - progress : progress;
            final float alpha = entering ? Math.min(1f, progress * 1.8f) : 1f - progress;
            frame.setPosition(leash, x + travelX * distance, y + travelY * distance)
                    .setAlpha(leash, alpha).apply();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                frame.close();
                if (mAnimations.remove(transition, animator)) {
                    finishCallback.onTransitionFinished(null);
                }
            }
        });
        animator.start();
        return true;
    }

    @Override
    public void onTransitionConsumed(IBinder transition, boolean aborted,
            @Nullable SurfaceControl.Transaction finishT) {
        final ValueAnimator animator = mAnimations.remove(transition);
        if (animator != null) animator.cancel();
        mRestoreIfPinRejected.run();
    }
}

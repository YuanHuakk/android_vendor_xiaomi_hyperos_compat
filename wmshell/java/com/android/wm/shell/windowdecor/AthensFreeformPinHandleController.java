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
import static android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM;
import static android.view.Display.DEFAULT_DISPLAY;
import static android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
import static android.view.WindowManager.TRANSIT_TO_FRONT;

import android.annotation.Nullable;
import android.app.ActivityManager;
import android.app.ActivityManager.RunningTaskInfo;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Slog;
import android.view.Display;
import android.view.Gravity;
import android.view.SurfaceControl;
import android.view.WindowManager;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.window.WindowContainerToken;
import android.window.WindowContainerTransaction;

import com.android.wm.shell.R;
import com.android.wm.shell.ShellTaskOrganizer;
import com.android.wm.shell.common.DisplayController;
import com.android.wm.shell.common.DisplayLayout;
import com.android.wm.shell.sysui.KeyguardChangeListener;
import com.android.wm.shell.sysui.ShellController;
import com.android.wm.shell.sysui.UserChangeListener;
import com.android.wm.shell.transition.Transitions;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Restores the organizer's pinned freeform tasks from independent display-edge buttons. */
public final class AthensFreeformPinHandleController implements
        ShellTaskOrganizer.TaskAppearedListener, ShellTaskOrganizer.TaskInfoChangedListener,
        ShellTaskOrganizer.TaskVanishedListener, KeyguardChangeListener, UserChangeListener,
        DisplayController.OnDisplaysChangedListener {
    private static final String TAG = "AthensFreeformPin";
    private static final int TOUCH_TARGET_DP = 48;
    private static final int BUTTON_GAP_DP = 8;
    private static final int TAB_WIDTH_DP = 28;
    private static final int TAB_HEIGHT_DP = 38;
    private static final int ICON_SIZE_DP = 18;
    private static final long RESTORE_COOLDOWN_MS = 1200;

    private final Context mContext;
    private final ShellTaskOrganizer mTaskOrganizer;
    private final ShellController mShellController;
    private final DisplayController mDisplayController;
    private final Transitions mTransitions;
    private final KeyguardManager mKeyguard;
    private final PowerManager mPower;
    private final Map<Integer, PinHandle> mHandles = new HashMap<>();
    private final Runnable mRefresh = this::refreshHandles;

    private Handler mHandler;
    private Context mUserContext;
    private Context mOverlayContext;
    private int mUserId;
    private boolean mKeyguardVisible;
    private boolean mInFixedRotation;

    private final BroadcastReceiver mDisplayPowerReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                clearHandles();
            } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                scheduleRefresh();
            }
        }
    };

    public AthensFreeformPinHandleController(Context context, ShellTaskOrganizer taskOrganizer,
            ShellController shellController, DisplayController displayController,
            Transitions transitions) {
        mContext = context;
        mTaskOrganizer = taskOrganizer;
        mShellController = shellController;
        mDisplayController = displayController;
        mTransitions = transitions;
        mKeyguard = context.getSystemService(KeyguardManager.class);
        mPower = context.getSystemService(PowerManager.class);
    }

    /** Registers the listeners on the Shell main executor after Shell initialization. */
    public void start() {
        if (mHandler != null || !"athens".equals(Build.DEVICE)) {
            return;
        }
        mHandler = Handler.createAsync(Objects.requireNonNull(Looper.myLooper()));
        mShellController.addKeyguardChangeListener(this);
        mShellController.addUserChangeListener(this);
        mDisplayController.addDisplayWindowListener(this);
        mTaskOrganizer.addTaskAppearedListener(this);
        mTaskOrganizer.addTaskInfoChangedListener(this);
        mTaskOrganizer.addTaskVanishedListener(this);
        final IntentFilter power = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        power.addAction(Intent.ACTION_SCREEN_ON);
        mContext.registerReceiver(mDisplayPowerReceiver, power, null, mHandler,
                Context.RECEIVER_NOT_EXPORTED);
        scheduleRefresh();
    }

    /** Removes all listeners and windows on the Shell main executor. */
    public void stop() {
        if (mHandler == null) {
            return;
        }
        mContext.unregisterReceiver(mDisplayPowerReceiver);
        mTaskOrganizer.removeTaskVanishedListener(this);
        mTaskOrganizer.removeTaskInfoChangedListener(this);
        mTaskOrganizer.removeTaskAppearedListener(this);
        mDisplayController.removeDisplayWindowListener(this);
        mShellController.removeUserChangeListener(this);
        mShellController.removeKeyguardChangeListener(this);
        clearHandles();
        mHandler.removeCallbacks(mRefresh);
        mHandler = null;
        mOverlayContext = null;
        mUserContext = null;
        mKeyguardVisible = false;
        mInFixedRotation = false;
    }

    @Override
    public void onTaskAppeared(RunningTaskInfo info, SurfaceControl leash) {
        onTaskInfoChanged(info);
    }

    @Override
    public void onTaskInfoChanged(RunningTaskInfo info) {
        if (info.athensFreeformPinSide != ATHENS_FREEFORM_PIN_NONE
                || mHandles.containsKey(info.taskId)) {
            scheduleRefresh();
        }
    }

    @Override
    public void onTaskVanished(RunningTaskInfo info) {
        onTaskInfoChanged(info);
    }

    @Override
    public void onUserChanged(int userId, Context userContext) {
        clearHandles();
        mOverlayContext = null;
        mUserContext = userContext;
        mUserId = userId;
        scheduleRefresh();
    }

    @Override
    public void onKeyguardVisibilityChanged(boolean visible, boolean occluded,
            boolean animatingDismiss) {
        mKeyguardVisible = visible || animatingDismiss;
        if (mKeyguardVisible) {
            clearHandles();
        } else {
            scheduleRefresh();
        }
    }

    @Override
    public void onKeyguardDismissAnimationFinished() {
        mKeyguardVisible = false;
        scheduleRefresh();
    }

    @Override
    public void onDisplayAdded(int displayId) {
        if (displayId == DEFAULT_DISPLAY) {
            scheduleRefresh();
        }
    }

    @Override
    public void onDisplayRemoved(int displayId) {
        if (displayId == DEFAULT_DISPLAY) {
            clearHandles();
            mOverlayContext = null;
            mInFixedRotation = false;
        }
    }

    @Override
    public void onDisplayConfigurationChanged(int displayId, Configuration newConfig,
            DisplayLayout oldLayout) {
        if (displayId == DEFAULT_DISPLAY) {
            scheduleRefresh();
        }
    }

    @Override
    public void onStableInsetsChanging(int displayId, DisplayLayout oldLayout) {
        if (displayId == DEFAULT_DISPLAY) {
            scheduleRefresh();
        }
    }

    @Override
    public void onFixedRotationStarted(int displayId, int newRotation) {
        if (displayId == DEFAULT_DISPLAY) {
            mInFixedRotation = true;
            clearHandles();
        }
    }

    @Override
    public void onFixedRotationFinished(int displayId) {
        if (displayId == DEFAULT_DISPLAY) {
            mInFixedRotation = false;
            scheduleRefresh();
        }
    }

    private void scheduleRefresh() {
        if (mHandler != null && !mHandler.hasCallbacks(mRefresh)) {
            // Organizer callbacks may hold the organizer lock.
            mHandler.post(mRefresh);
        }
    }

    private boolean canShowHandles() {
        return mHandler != null && mUserContext != null && !mKeyguardVisible && !mInFixedRotation
                && mUserId == ActivityManager.getCurrentUser() && mKeyguard != null
                && !mKeyguard.isKeyguardLocked() && mPower != null && mPower.isInteractive();
    }

    @Nullable
    private PinTarget getTarget(@Nullable RunningTaskInfo info, DisplayLayout layout) {
        if (info == null || info.displayId != DEFAULT_DISPLAY || info.userId != mUserId
                || info.getWindowingMode() != WINDOWING_MODE_FREEFORM || info.token == null
                || !info.supportsAthensFreeformPin) {
            return null;
        }
        final int side = info.athensFreeformPinSide;
        if (side != ATHENS_FREEFORM_PIN_LEFT && side != ATHENS_FREEFORM_PIN_RIGHT) {
            return null;
        }
        final int rotation = info.configuration.windowConfiguration.getRotation();
        if (rotation >= 0 && rotation != layout.rotation()) {
            return null;
        }
        final ComponentName activity = info.realActivity != null ? info.realActivity
                : info.baseActivity;
        return activity == null ? null : new PinTarget(info.taskId, side,
                info.athensFreeformPinCenterY, info.athensFreeformPinGeneration,
                info.token, activity);
    }

    @Nullable
    private Context getOverlayContext() {
        if (mOverlayContext == null) {
            final Display display = mDisplayController.getDisplay(DEFAULT_DISPLAY);
            if (display != null) {
                mOverlayContext = mUserContext.createDisplayContext(display)
                        .createWindowContext(TYPE_APPLICATION_OVERLAY, null);
            }
        }
        return mOverlayContext;
    }

    private void refreshHandles() {
        final DisplayLayout layout = mDisplayController.getDisplayLayout(DEFAULT_DISPLAY);
        if (layout == null || !canShowHandles()) {
            clearHandles();
            return;
        }

        final Rect stable = new Rect();
        layout.getStableBounds(stable);
        final int size = Math.round(TOUCH_TARGET_DP * layout.density());
        final int gap = Math.round(BUTTON_GAP_DP * layout.density());
        if (size <= 0 || stable.width() < size || stable.height() < size) {
            clearHandles();
            return;
        }
        final ArrayList<PinTarget> left = new ArrayList<>();
        final ArrayList<PinTarget> right = new ArrayList<>();
        for (RunningTaskInfo info : mTaskOrganizer.getRunningTasks(DEFAULT_DISPLAY)) {
            final PinTarget target = getTarget(info, layout);
            if (target != null) {
                (target.side() == ATHENS_FREEFORM_PIN_LEFT ? left : right).add(target);
            }
        }

        final Set<Integer> visibleHandles = new HashSet<>();
        displaySide(left, stable, stable.left, size, gap, visibleHandles);
        displaySide(right, stable, stable.right - size, size, gap, visibleHandles);
        mHandles.entrySet().removeIf(entry -> {
            if (visibleHandles.contains(entry.getKey())) {
                return false;
            }
            removeHandle(entry.getValue());
            return true;
        });
    }

    private void displaySide(List<PinTarget> targets, Rect stable, int x, int size, int gap,
            Set<Integer> visibleHandles) {
        targets.sort(Comparator.comparingInt(PinTarget::centerY).thenComparingInt(PinTarget::taskId));
        final int stride = size + gap;
        final int count = Math.min(targets.size(), (stable.height() + gap) / stride);
        int minimumTop = stable.top;
        for (int i = 0; i < count; i++) {
            final PinTarget target = targets.get(i);
            final int top = fitHandleTop(target.centerY(), minimumTop, stable.bottom, size,
                    stride, count - i - 1);
            if (displayHandle(target, new Rect(x, top, x + size, top + size))) {
                visibleHandles.add(target.taskId());
                minimumTop = top + stride;
            }
        }
    }

    static int fitHandleTop(int centerY, int minimumTop, int bottom, int size,
            int stride, int remaining) {
        // Leave a full tap target plus spacing for each later handle on this side.
        final int maximumTop = bottom - size - remaining * stride;
        return Math.clamp((long) centerY - size / 2, minimumTop, maximumTop);
    }

    private boolean displayHandle(PinTarget target, Rect bounds) {
        PinHandle handle = mHandles.get(target.taskId());
        if (handle != null && !handle.target.equals(target)) {
            removeHandle(handle);
            mHandles.remove(target.taskId());
            handle = null;
        }
        try {
            if (handle == null) {
                final Context context = getOverlayContext();
                if (context == null) {
                    return false;
                }
                handle = new PinHandle(context, target, bounds);
                handle.windowManager.addView(handle.button, handle.params);
                mHandles.put(target.taskId(), handle);
            } else if (!handle.bounds.equals(bounds)) {
                handle.bounds.set(bounds);
                handle.position(bounds);
                handle.windowManager.updateViewLayout(handle.button, handle.params);
            }
            return true;
        } catch (WindowManager.BadTokenException | WindowManager.InvalidDisplayException
                | IllegalArgumentException | SecurityException e) {
            Slog.w(TAG, "Unable to attach pinned task edge handle", e);
            if (handle != null && mHandles.remove(target.taskId(), handle)) {
                removeHandle(handle);
            }
            mOverlayContext = null;
            return false;
        }
    }

    private void restore(PinHandle handle) {
        if (mHandles.get(handle.target.taskId()) != handle || !handle.button.isEnabled()
                || !canShowHandles()) {
            return;
        }
        final DisplayLayout layout = mDisplayController.getDisplayLayout(DEFAULT_DISPLAY);
        if (layout == null || !handle.target.equals(getTarget(
                mTaskOrganizer.getRunningTaskInfo(handle.target.taskId()), layout))) {
            scheduleRefresh();
            return;
        }

        startRestore(handle.target, handle, null /* sidebarRequest */);
    }

    @Override
    public void onAthensSidebarPinRestore(RunningTaskInfo info, IBinder requestToken) {
        if (!canShowHandles()) {
            return;
        }
        final DisplayLayout layout = mDisplayController.getDisplayLayout(DEFAULT_DISPLAY);
        final PinTarget requested = layout == null ? null : getTarget(info, layout);
        if (requested == null || !requested.equals(getTarget(
                mTaskOrganizer.getRunningTaskInfo(info.taskId), layout))) {
            return;
        }
        final PinHandle handle = mHandles.get(info.taskId);
        startRestore(requested,
                handle != null && requested.equals(handle.target) ? handle : null, requestToken);
    }

    private void startRestore(PinTarget target, @Nullable PinHandle handle,
            @Nullable IBinder sidebarRequest) {
        if (handle != null && !handle.button.isEnabled()) {
            return;
        }
        final WindowContainerToken token = target.token();
        final int centerY = handle == null ? target.centerY() : handle.bounds.centerY();
        final WindowContainerTransaction wct = new WindowContainerTransaction();
        if (sidebarRequest == null) {
            wct.setAthensFreeformPin(token, target.generation(), ATHENS_FREEFORM_PIN_NONE, centerY);
        } else {
            wct.restoreAthensFreeformPinFromSidebar(
                    token, target.generation(), centerY, sidebarRequest);
        }
        wct.reorder(token, true /* onTop */, false /* includingParents */);
        if (handle != null) {
            handle.button.setEnabled(false);
        }
        try {
            mTransitions.startTransition(TRANSIT_TO_FRONT, wct,
                    AthensFreeformTransition.restore(mContext, token, target.side()));
            if (handle != null) {
                mHandler.postDelayed(handle.endCooldown, RESTORE_COOLDOWN_MS);
            }
        } catch (IllegalArgumentException | SecurityException e) {
            if (handle != null) {
                handle.endCooldown.run();
            }
            Slog.w(TAG, "Pinned task changed before the restore could start", e);
        }
    }

    private void removeHandle(PinHandle handle) {
        mHandler.removeCallbacks(handle.endCooldown);
        handle.button.setOnClickListener(null);
        try {
            handle.windowManager.removeViewImmediate(handle.button);
        } catch (IllegalArgumentException ignored) {
            // WindowManager may already have detached the view after display removal.
        }
    }

    private void clearHandles() {
        for (PinHandle handle : mHandles.values()) {
            removeHandle(handle);
        }
        mHandles.clear();
    }

    private record PinTarget(int taskId, int side, int centerY, long generation,
            WindowContainerToken token, ComponentName activity) {}

    private final class PinHandle {
        final PinTarget target;
        final Rect bounds;
        final WindowManager windowManager;
        final WindowManager.LayoutParams params;
        final ImageButton button;
        final Runnable endCooldown;

        PinHandle(Context context, PinTarget target, Rect bounds) {
            this.target = target;
            this.bounds = new Rect(bounds);
            windowManager = context.getSystemService(WindowManager.class);
            button = new ImageButton(context);
            final PackageManager packages = context.getPackageManager();
            final String packageName = target.activity().getPackageName();
            CharSequence label = packageName;
            Drawable icon = packages.getDefaultActivityIcon();
            try {
                final ApplicationInfo app = packages.getApplicationInfo(packageName, 0);
                label = packages.getApplicationLabel(app);
                icon = packages.getApplicationIcon(app);
            } catch (PackageManager.NameNotFoundException ignored) {
                // The task may disappear between the organizer callback and the icon load.
            }
            button.setImageDrawable(icon);
            button.setContentDescription(context.getString(R.string.restore_button_text, label));
            button.setScaleType(ImageView.ScaleType.FIT_CENTER);
            styleButton(context);
            button.setFilterTouchesWhenObscured(true);
            button.setOnClickListener(view -> restore(this));
            endCooldown = () -> {
                button.setEnabled(true);
                scheduleRefresh();
            };

            params = new WindowManager.LayoutParams(bounds.width(), bounds.height(),
                    TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.LEFT;
            params.setFitInsetsTypes(0);
            params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            params.setTrustedOverlay();
            params.setTitle("AthensFreeformPin:" + target.taskId());
            position(bounds);
        }

        private void styleButton(Context context) {
            final float density = context.getResources().getDisplayMetrics().density;
            final boolean left = target.side() == ATHENS_FREEFORM_PIN_LEFT;
            final int tabWidth = Math.round(TAB_WIDTH_DP * density);
            final int tabHeight = Math.round(TAB_HEIGHT_DP * density);
            final int iconSize = Math.round(ICON_SIZE_DP * density);
            final int horizontalInset = bounds.width() - tabWidth;
            final int verticalInset = (bounds.height() - tabHeight) / 2;
            final int iconX = (tabWidth - iconSize) / 2;
            final int iconY = (bounds.height() - iconSize) / 2;
            final float outerRadius = 4 * density;
            final float innerRadius = 13 * density;
            final float leftRadius = left ? outerRadius : innerRadius;
            final float rightRadius = left ? innerRadius : outerRadius;
            final boolean dark = (context.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            final GradientDrawable tab = new GradientDrawable();
            tab.setColor(context.getColor(dark ? android.R.color.system_neutral1_900
                    : android.R.color.system_neutral1_50));
            tab.setCornerRadii(new float[] {leftRadius, leftRadius, rightRadius, rightRadius,
                    rightRadius, rightRadius, leftRadius, leftRadius});
            final RippleDrawable ripple = new RippleDrawable(
                    ColorStateList.valueOf(dark ? 0x33FFFFFF : 0x22000000), tab, null);
            button.setBackground(new InsetDrawable(ripple, left ? 0 : horizontalInset,
                    verticalInset, left ? horizontalInset : 0, verticalInset));
            button.setPadding(left ? iconX : iconX + horizontalInset, iconY,
                    left ? iconX + horizontalInset : iconX, iconY);
        }

        void position(Rect bounds) {
            params.x = bounds.left;
            params.y = bounds.top;
            params.width = bounds.width();
            params.height = bounds.height();
        }
    }
}

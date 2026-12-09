package com.android.server.wm;

import android.annotation.Nullable;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.PackageManagerInternal;
import android.content.pm.ResolveInfo;
import android.os.UserHandle;

import java.util.Objects;

/** The launcher component and user authorized for one direct sidebar start. */
record AthensNormalFreeformLaunch(ComponentName component, int userId,
        @Nullable String aliasTarget) {

    @Nullable
    static AthensNormalFreeformLaunch verify(Intent intent, @Nullable String resolvedType,
            @Nullable PackageManagerInternal packageManager, int callingUid, int userId) {
        if (packageManager == null || resolvedType != null || !isLauncherIntent(intent)) {
            return null;
        }
        final ComponentName component = intent.getComponent();
        // An explicit PackageManager query may resolve a component without matching its filter.
        // Let the implicit query enforce both the launcher filter and the user's enabled state.
        final Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(component.getPackageName());
        for (ResolveInfo resolved : packageManager.queryIntentActivities(launcher,
                null /* resolvedType */, PackageManager.GET_RESOLVED_FILTER, callingUid, userId)) {
            final ActivityInfo info = resolved.activityInfo;
            // Implicit queries can also return a generated profile forwarder.
            if (resolved.targetUserId == UserHandle.USER_CURRENT && resolved.userHandle != null
                    && resolved.userHandle.getIdentifier() == userId && resolved.filter != null
                    && resolved.filter.hasAction(Intent.ACTION_MAIN)
                    && resolved.filter.hasCategory(Intent.CATEGORY_LAUNCHER)
                    && matchesActivity(component, userId, info)) {
                return new AthensNormalFreeformLaunch(component, userId, info.targetActivity);
            }
        }
        return null;
    }

    boolean matches(Intent intent, @Nullable ActivityInfo info, int resolvedUserId) {
        return userId == resolvedUserId && isLauncherIntent(intent)
                && component.equals(intent.getComponent())
                && matchesActivity(component, userId, info)
                && Objects.equals(aliasTarget, info.targetActivity);
    }

    private static boolean isLauncherIntent(@Nullable Intent intent) {
        if (intent == null || intent.getComponent() == null) {
            return false;
        }
        final String packageName = intent.getPackage();
        return Intent.ACTION_MAIN.equals(intent.getAction())
                && intent.hasCategory(Intent.CATEGORY_LAUNCHER)
                && intent.getCategories().size() == 1
                && intent.getSelector() == null && intent.getData() == null && intent.getType() == null
                && (packageName == null || packageName.equals(intent.getComponent().getPackageName()))
                && (intent.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0;
    }

    private static boolean matchesActivity(ComponentName component, int userId,
            @Nullable ActivityInfo info) {
        // PackageManager applies per-user enable overrides, which ActivityInfo.enabled lacks.
        return info != null && info.exported && info.applicationInfo != null
                && UserHandle.getUserId(info.applicationInfo.uid) == userId
                && component.getPackageName().equals(info.packageName)
                && component.getClassName().equals(info.name)
                && ActivityInfo.isResizeableMode(info.resizeMode);
    }
}

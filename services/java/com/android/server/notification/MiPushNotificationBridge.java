/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.notification;

import android.annotation.Nullable;
import android.app.Notification;
import android.app.NotificationChannel;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Binder;
import android.os.UserHandle;
import android.os.VibrationEffect;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.ArrayMap;

import com.android.internal.R;

import java.util.HexFormat;
import java.util.List;

/** Recognizes the notification format used by the stock Xiaomi push broker on AOSP. */
final class MiPushNotificationBridge {
    static final String BROKER = "com.xiaomi.xmsf";
    // Stock XMSF uses an untagged notification ID. Keep these IDs separate from the app's own.
    static final String FORWARDED_TAG = "com.android.server.notification.MiPushForwarded";
    private static final String FORWARDED_GROUP_PREFIX = FORWARDED_TAG + ":";
    private static final String BROKER_SUMMARY_CHANNEL = "groupSummary";

    private static final byte[] STOCK_CERT = HexFormat.of().parseHex(
            "c9009d01ebf9f5d0302bc71b2fe9aa9a47a432bba17308a3111b75d7b2149025");

    private MiPushNotificationBridge() {}

    static boolean isBrokerCaller(Context context, PackageManager pm, int uid, int userId) {
        if (!UserHandle.isApp(uid) || UserHandle.getUserId(uid) != userId
                || !context.getResources().getBoolean(
                        R.bool.config_enableMiPushNotificationForwarding)) {
            return false;
        }
        return Binder.withCleanCallingIdentity(() -> {
            try {
                ApplicationInfo broker = pm.getApplicationInfoAsUser(BROKER, 0, userId);
                if (broker.uid != uid || !broker.isSystemApp()) {
                    return false;
                }
                String[] packages = pm.getPackagesForUid(uid);
                return packages != null && packages.length == 1 && BROKER.equals(packages[0])
                        && pm.hasSigningCertificate(BROKER, STOCK_CERT,
                                PackageManager.CERT_INPUT_SHA256);
            } catch (PackageManager.NameNotFoundException e) {
                return false;
            }
        });
    }

    @Nullable
    static String getRequestedTarget(Notification notification) {
        if (notification.extras == null) {
            return null;
        }
        String target = notification.extras.getString("target_package");
        if (target == null || target.isEmpty() || BROKER.equals(target)) {
            return null;
        }
        return isChannelForTarget(notification.getChannelId(), target)
                || isBrokerGroupSummary(notification) ? target : null;
    }

    static boolean isBrokerGroupSummary(Notification notification) {
        return BROKER_SUMMARY_CHANNEL.equals(notification.getChannelId())
                && notification.isGroupSummary()
                && !TextUtils.isEmpty(notification.getGroup());
    }

    @Nullable
    static String toForwardedGroup(@Nullable String group) {
        return group == null ? null : FORWARDED_GROUP_PREFIX + group;
    }

    @Nullable
    static String toBrokerGroup(@Nullable String group) {
        return group != null && group.startsWith(FORWARDED_GROUP_PREFIX)
                ? group.substring(FORWARDED_GROUP_PREFIX.length()) : group;
    }

    @Nullable
    static String findForwardedChildChannel(List<NotificationRecord> records, String target,
            int userId, String group) {
        for (NotificationRecord record : records) {
            final StatusBarNotification sbn = record.getSbn();
            final Notification notification = sbn.getNotification();
            if (sbn.getUserId() == userId && target.equals(sbn.getPackageName())
                    && isForwarded(target, sbn.getOpPkg(), sbn.getTag())
                    && group.equals(notification.getGroup()) && !notification.isGroupSummary()
                    && isChannelForTarget(notification.getChannelId(), target)) {
                return notification.getChannelId();
            }
        }
        return null;
    }

    private static boolean isChannelForTarget(@Nullable String channelId, String target) {
        String channelPrefix = "mipush_" + target + "_";
        return channelId != null && channelId.startsWith(channelPrefix)
                && channelId.length() > channelPrefix.length();
    }

    /** The target must own and hold the same signature permission XMSF uses for delivery. */
    @Nullable
    static ApplicationInfo getTarget(Context context, PackageManager pm, String target, int userId) {
        return Binder.withCleanCallingIdentity(() -> {
            try {
                ApplicationInfo app = pm.getApplicationInfoAsUser(target, 0, userId);
                if (!UserHandle.isApp(app.uid) || UserHandle.getUserId(app.uid) != userId
                        || !app.enabled || app.isInstantApp()) {
                    return null;
                }
                String permission = target + ".permission.MIPUSH_RECEIVE";
                PermissionInfo info = pm.getPermissionInfo(permission, 0);
                return target.equals(info.packageName)
                        && info.getProtection() == PermissionInfo.PROTECTION_SIGNATURE
                        && context.checkPermission(permission, -1, app.uid)
                                == PackageManager.PERMISSION_GRANTED ? app : null;
            } catch (PackageManager.NameNotFoundException e) {
                return null;
            }
        });
    }

    static boolean canPostForTarget(ApplicationInfo target, Notification notification) {
        // These intents can run without the user opening the notification.
        return (target.flags & ApplicationInfo.FLAG_STOPPED) == 0
                || (notification.fullScreenIntent == null
                        && notification.getBubbleMetadata() == null
                        && notification.deleteIntent == null);
    }

    static boolean isForwarded(String pkg, String opPkg, @Nullable String tag) {
        return FORWARDED_TAG.equals(tag) && BROKER.equals(opPkg) && !BROKER.equals(pkg);
    }

    /** Keeps the target app's icon on system-generated summaries for delegated pushes. */
    static Icon getAutoGroupSummaryIcon(StatusBarNotification source, Icon summaryIcon) {
        String target = source.getPackageName();
        Notification notification = source.getNotification();
        if (!BROKER.equals(source.getOpPkg()) || BROKER.equals(target)
                || !isChannelForTarget(notification.getChannelId(), target)
                || notification.extras == null
                || summaryIcon == null || summaryIcon.getType() != Icon.TYPE_RESOURCE
                || !"android".equals(summaryIcon.getResPackage())
                || summaryIcon.getResId() != R.drawable.ic_notification_summary_auto) {
            return summaryIcon;
        }
        ApplicationInfo app = notification.extras.getParcelable(
                Notification.EXTRA_BUILDER_APPLICATION_INFO, ApplicationInfo.class);
        if (app == null || !target.equals(app.packageName)) {
            return summaryIcon;
        }
        int icon = app.icon != 0 ? app.icon : app.logo;
        return icon != 0 ? Icon.createWithResource(target, icon) : summaryIcon;
    }

    static NotificationChannel copyChannel(NotificationChannel source, String channelId,
            int importance, String targetPackage) {
        final NotificationChannel channel = new NotificationChannel(channelId, source.getName(),
                importance);
        channel.setDescription(source.getDescription());
        channel.enableLights(source.shouldShowLights());
        channel.setLightColor(source.getLightColor());
        final VibrationEffect vibration = source.getVibrationEffect();
        if (vibration != null) {
            channel.setVibrationEffect(vibration);
        } else {
            channel.setVibrationPattern(source.getVibrationPattern());
        }
        channel.enableVibration(source.shouldVibrate());
        channel.setShowBadge(source.canShowBadge());
        final Uri sound = source.getSound();
        if (sound == null || Settings.System.DEFAULT_NOTIFICATION_URI.equals(sound)
                || (ContentResolver.SCHEME_ANDROID_RESOURCE.equals(sound.getScheme())
                        && (targetPackage.equals(sound.getAuthority())
                                || "android".equals(sound.getAuthority())))) {
            channel.setSound(sound, source.getAudioAttributes());
        }
        return channel;
    }

    static void collectForwarded(List<NotificationRecord> records, int userId,
            @Nullable Integer id, ArrayMap<String, StatusBarNotification> matching) {
        for (NotificationRecord record : records) {
            final StatusBarNotification sbn = record.getSbn();
            if (sbn.getUserId() == userId && (id == null || sbn.getId() == id)
                    && MiPushNotificationBridge.isForwarded(sbn.getPackageName(),
                            sbn.getOpPkg(), sbn.getTag())) {
                matching.put(sbn.getKey(), sbn);
            }
        }
    }
}

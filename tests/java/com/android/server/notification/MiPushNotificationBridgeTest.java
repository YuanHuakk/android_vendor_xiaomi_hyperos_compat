/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.notification;

import static com.google.common.truth.Truth.assertThat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.content.res.Resources;
import android.graphics.drawable.Icon;
import android.service.notification.StatusBarNotification;

import com.android.internal.R;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class MiPushNotificationBridgeTest {
    private static final String XMSF = MiPushNotificationBridge.BROKER;
    private static final String TARGET = "com.example.chat_app";
    private static final int XMSF_UID = 10420;
    private static final int TARGET_UID = 10500;

    @Test
    public void matchesOnlyTargetNamespaceWithNonemptySuffix() {
        assertThat(requestedTarget(TARGET, "mipush_com.example.chat_app_inbox_1"))
                .isEqualTo(TARGET);
        assertThat(requestedTarget(TARGET, "mipush_com.example.chat_app_")).isNull();
        assertThat(requestedTarget(TARGET, "mipush_com.example.chat_app2_inbox")).isNull();
        assertThat(requestedTarget(TARGET, "mipush|com.example.chat_app|inbox")).isNull();
        assertThat(requestedTarget(null, "mipush_com.example.chat_app_inbox")).isNull();
        assertThat(requestedTarget(XMSF, "mipush_com.xiaomi.xmsf_inbox")).isNull();
    }

    @Test
    public void delegatedAutomaticSummaryUsesTargetIconInsteadOfSystemFallback() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Notification notification = new Notification.Builder(context,
                "mipush_com.example.chat_app_inbox").build();
        ApplicationInfo app = new ApplicationInfo();
        app.packageName = TARGET;
        app.icon = 0x7f010001;
        notification.extras.putParcelable(Notification.EXTRA_BUILDER_APPLICATION_INFO, app);
        StatusBarNotification source = mock(StatusBarNotification.class);
        when(source.getPackageName()).thenReturn(TARGET);
        when(source.getOpPkg()).thenReturn(XMSF);
        when(source.getNotification()).thenReturn(notification);
        Icon fallback = Icon.createWithResource("android", R.drawable.ic_notification_summary_auto);
        Icon custom = Icon.createWithResource(TARGET, 0x7f010002);

        Icon icon = MiPushNotificationBridge.getAutoGroupSummaryIcon(source, fallback);
        assertThat(icon.getResPackage()).isEqualTo(TARGET);
        assertThat(icon.getResId()).isEqualTo(app.icon);
        assertThat(MiPushNotificationBridge.getAutoGroupSummaryIcon(source, custom))
                .isSameInstanceAs(custom);

        when(source.getOpPkg()).thenReturn(TARGET);
        assertThat(MiPushNotificationBridge.getAutoGroupSummaryIcon(source, fallback))
                .isSameInstanceAs(fallback);
    }

    @Test
    public void checksProductConfigUserUidSystemFlagAndSignature() throws Exception {
        Context context = mock(Context.class);
        Resources resources = mock(Resources.class);
        when(context.getResources()).thenReturn(resources);
        PackageManager pm = mock(PackageManager.class);
        ApplicationInfo broker = new ApplicationInfo();
        broker.flags = ApplicationInfo.FLAG_SYSTEM;
        broker.uid = XMSF_UID;
        when(resources.getBoolean(R.bool.config_enableMiPushNotificationForwarding)).thenReturn(true);
        when(pm.getApplicationInfoAsUser(XMSF, 0, 0)).thenReturn(broker);
        when(pm.getPackagesForUid(XMSF_UID)).thenReturn(new String[] {XMSF});
        when(pm.hasSigningCertificate(eq(XMSF), any(byte[].class),
                eq(PackageManager.CERT_INPUT_SHA256))).thenReturn(true);

        assertThat(MiPushNotificationBridge.isBrokerCaller(context, pm, XMSF_UID, 0)).isTrue();
        assertThat(MiPushNotificationBridge.isBrokerCaller(context, pm, XMSF_UID, 10)).isFalse();
        assertThat(MiPushNotificationBridge.isBrokerCaller(context, pm, TARGET_UID, 0)).isFalse();

        when(pm.getPackagesForUid(XMSF_UID)).thenReturn(new String[] {XMSF, TARGET});
        assertThat(MiPushNotificationBridge.isBrokerCaller(context, pm, XMSF_UID, 0)).isFalse();
        when(pm.getPackagesForUid(XMSF_UID)).thenReturn(new String[] {XMSF});
        broker.flags = 0;
        assertThat(MiPushNotificationBridge.isBrokerCaller(context, pm, XMSF_UID, 0)).isFalse();
        broker.flags = ApplicationInfo.FLAG_SYSTEM;
        when(pm.hasSigningCertificate(eq(XMSF), any(byte[].class),
                eq(PackageManager.CERT_INPUT_SHA256))).thenReturn(false);
        assertThat(MiPushNotificationBridge.isBrokerCaller(context, pm, XMSF_UID, 0)).isFalse();

        when(pm.hasSigningCertificate(eq(XMSF), any(byte[].class),
                eq(PackageManager.CERT_INPUT_SHA256))).thenReturn(true);
        when(resources.getBoolean(R.bool.config_enableMiPushNotificationForwarding)).thenReturn(false);
        assertThat(MiPushNotificationBridge.isBrokerCaller(context, pm, XMSF_UID, 0)).isFalse();
    }

    @Test
    public void requiresEnabledTargetWithItsOwnSignatureReceiverPermission() throws Exception {
        Context context = mock(Context.class);
        PackageManager pm = mock(PackageManager.class);
        ApplicationInfo app = new ApplicationInfo();
        app.uid = TARGET_UID;
        app.enabled = true;
        final String permission = TARGET + ".permission.MIPUSH_RECEIVE";
        PermissionInfo info = new PermissionInfo();
        info.packageName = TARGET;
        info.protectionLevel = PermissionInfo.PROTECTION_SIGNATURE;
        when(pm.getApplicationInfoAsUser(TARGET, 0, 0)).thenReturn(app);
        when(pm.getPermissionInfo(permission, 0)).thenReturn(info);
        when(context.checkPermission(permission, -1, TARGET_UID))
                .thenReturn(PackageManager.PERMISSION_GRANTED);

        assertThat(MiPushNotificationBridge.getTarget(context, pm, TARGET, 0)).isSameInstanceAs(app);
        info.packageName = XMSF;
        assertThat(MiPushNotificationBridge.getTarget(context, pm, TARGET, 0)).isNull();
        info.packageName = TARGET;
        app.flags = ApplicationInfo.FLAG_STOPPED;
        assertThat(MiPushNotificationBridge.getTarget(context, pm, TARGET, 0)).isSameInstanceAs(app);
    }

    @Test
    public void stoppedTargetAllowsUserTapAndRejectsOtherIntentTriggers() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PendingIntent tap = PendingIntent.getActivity(context, 0,
                new Intent(Intent.ACTION_MAIN).setPackage(context.getPackageName()),
                PendingIntent.FLAG_IMMUTABLE);
        ApplicationInfo app = new ApplicationInfo();
        app.flags = ApplicationInfo.FLAG_STOPPED;
        Notification notification = new Notification();
        notification.contentIntent = tap;
        assertThat(MiPushNotificationBridge.canPostForTarget(app, notification)).isTrue();

        notification.fullScreenIntent = tap;
        assertThat(MiPushNotificationBridge.canPostForTarget(app, notification)).isFalse();
        notification.fullScreenIntent = null;

        notification.deleteIntent = tap;
        assertThat(MiPushNotificationBridge.canPostForTarget(app, notification)).isFalse();
        notification.deleteIntent = null;

        notification.setBubbleMetadata(new Notification.BubbleMetadata.Builder("mipush-test")
                .setAutoExpandBubble(true).build());
        assertThat(MiPushNotificationBridge.canPostForTarget(app, notification)).isFalse();

        app.flags = 0;
        assertThat(MiPushNotificationBridge.canPostForTarget(app, notification)).isTrue();
        tap.cancel();
    }

    private static String requestedTarget(String target, String channelId) {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Notification.Builder builder = new Notification.Builder(context, channelId);
        builder.getExtras().putString("target_package", target);
        return MiPushNotificationBridge.getRequestedTarget(builder.build());
    }
}

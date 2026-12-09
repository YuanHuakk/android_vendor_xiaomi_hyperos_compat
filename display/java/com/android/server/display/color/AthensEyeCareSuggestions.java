/*
 * Copyright (C) 2026 The Android Open Source Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.display.color;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Handler;
import android.os.UserHandle;
import android.provider.Settings;
import android.provider.Settings.Secure;

import java.time.LocalDate;
import java.util.Objects;
import java.util.function.BiConsumer;

/** Offers eye care for stock reading apps at most once a day, up to three times per user. */
final class AthensEyeCareSuggestions {
    static final String SETTING_ENABLED = "athens_eye_care_suggestions";
    private static final String SETTING_COUNT = "athens_eye_care_suggestion_count";
    private static final String SETTING_DATE = "athens_eye_care_suggestion_date";
    private static final String CHANNEL = "ATHENS_EYE_CARE";
    private static final String ENABLE = "android.athens.eye_care.ENABLE";
    private static final String DISMISS = "android.athens.eye_care.DISMISS";
    private static final int NOTIFICATION_ID = 1;
    private static final int MAX_SUGGESTIONS = 3;

    record Labels(int channel, int title, int message, int enable, int dismiss) {}

    private final Context mContext;
    private final Handler mHandler;
    private final NotificationManager mNotifications;
    private final BiConsumer<Integer, String> mOnEnable;
    private final Labels mLabels;
    private int mShownUser = UserHandle.USER_NULL;
    private String mShownPackage;

    AthensEyeCareSuggestions(Context context, Handler handler, BiConsumer<Integer, String> onEnable,
            Labels labels) {
        mContext = context;
        mHandler = handler;
        mNotifications = context.getSystemService(NotificationManager.class);
        mOnEnable = onEnable;
        mLabels = labels;
    }

    void register() {
        final IntentFilter filter = new IntentFilter(ENABLE);
        filter.addAction(DISMISS);
        filter.addDataScheme("package");
        mContext.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                final int user = intent.getIntExtra(Intent.EXTRA_USER_HANDLE, UserHandle.USER_NULL);
                if (user == UserHandle.USER_NULL || user != ActivityManager.getCurrentUser()) return;
                if (DISMISS.equals(intent.getAction())) {
                    Secure.putIntForUser(mContext.getContentResolver(), SETTING_ENABLED, 0, user);
                } else if (ENABLE.equals(intent.getAction()) && intent.getData() != null) {
                    mOnEnable.accept(user, intent.getData().getSchemeSpecificPart());
                }
                clear();
            }
        }, filter, null, mHandler, Context.RECEIVER_NOT_EXPORTED);
    }

    void update(int user, String packageName) {
        if (mShownUser == user && Objects.equals(packageName, mShownPackage)) return;
        clear();
        if (user == UserHandle.USER_NULL || packageName == null) return;

        final var resolver = mContext.getContentResolver();
        final int count = Secure.getIntForUser(resolver, SETTING_COUNT, 0, user);
        final String today = LocalDate.now().toString();
        if (count >= MAX_SUGGESTIONS || today.equals(Secure.getStringForUser(resolver, SETTING_DATE,
                user))) return;

        final Context userContext = mContext.createContextAsUser(UserHandle.of(user), 0);
        final NotificationManager manager = userContext.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,
                userContext.getText(mLabels.channel()),
                NotificationManager.IMPORTANCE_LOW));
        final PendingIntent settings = PendingIntent.getActivityAsUser(mContext, 0,
                new Intent(Settings.ACTION_NIGHT_DISPLAY_SETTINGS).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE, null, UserHandle.of(user));
        final Notification notification = new Notification.Builder(userContext, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(userContext.getText(mLabels.title()))
                .setContentText(userContext.getText(mLabels.message()))
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(settings)
                .setAutoCancel(true)
                .addAction(new Notification.Action.Builder((Icon) null,
                        userContext.getText(mLabels.enable()),
                        action(ENABLE, user, packageName)).build())
                .addAction(new Notification.Action.Builder((Icon) null,
                        userContext.getText(mLabels.dismiss()),
                        action(DISMISS, user, packageName)).build())
                .build();
        mNotifications.notifyAsUser(CHANNEL, NOTIFICATION_ID, notification, UserHandle.of(user));
        mShownUser = user;
        mShownPackage = packageName;
        Secure.putStringForUser(resolver, SETTING_DATE, today, user);
        Secure.putIntForUser(resolver, SETTING_COUNT, count + 1, user);
    }

    private PendingIntent action(String action, int user, String packageName) {
        final Intent intent = new Intent(action).setPackage(mContext.getPackageName())
                .setData(Uri.fromParts("package", packageName, null))
                .putExtra(Intent.EXTRA_USER_HANDLE, user);
        return PendingIntent.getBroadcast(mContext, user, intent, PendingIntent.FLAG_IMMUTABLE
                | PendingIntent.FLAG_ONE_SHOT);
    }

    void clear() {
        if (mShownUser != UserHandle.USER_NULL) {
            mNotifications.cancelAsUser(CHANNEL, NOTIFICATION_ID, UserHandle.of(mShownUser));
            mShownUser = UserHandle.USER_NULL;
            mShownPackage = null;
        }
    }
}

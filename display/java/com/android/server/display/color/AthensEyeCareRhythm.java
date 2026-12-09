/*
 * Copyright (C) 2026 The Android Open Source Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.display.color;

import android.content.ContentResolver;
import android.os.UserHandle;
import android.provider.Settings.Secure;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.StringJoiner;
import java.util.TreeMap;

/** Learns the panel's rhythmic hours from local screen transitions. */
final class AthensEyeCareRhythm {
    private static final String SETTING = "athens_eye_care_screen_times";
    private static final int MAX_DAYS = 7;
    private static final int MINUTES_PER_HOUR = 60;
    private static final int DEFAULT_WAKE = 7 * MINUTES_PER_HOUR;
    private static final int DEFAULT_SLEEP = 22 * MINUTES_PER_HOUR;
    private static final int UNSAMPLED = -1;

    private record Day(int wake, int sleep) {}

    private final ContentResolver mResolver;
    private final TreeMap<LocalDate, Day> mDays = new TreeMap<>();
    private int mUser = UserHandle.USER_NULL;

    AthensEyeCareRhythm(ContentResolver resolver) {
        mResolver = resolver;
    }

    void startUser(int user) {
        if (mUser == user) return;
        mUser = user;
        mDays.clear();
        final String saved = Secure.getStringForUser(mResolver, SETTING, user);
        if (saved == null) return;
        for (String line : saved.split(",")) {
            final String[] fields = line.split(":");
            if (fields.length != 3) continue;
            try {
                final LocalDate date = LocalDate.parse(fields[0]);
                final int wake = Integer.parseInt(fields[1]);
                final int sleep = Integer.parseInt(fields[2]);
                if ((wake == UNSAMPLED || (wake >= 300 && wake < 600))
                        && sleep >= 1200 && sleep < 1440) {
                    mDays.put(date, new Day(wake, sleep));
                }
            } catch (DateTimeParseException | NumberFormatException ignored) {
                // A malformed day must not prevent the other samples from loading.
            }
        }
        trim();
    }

    void stopUser() {
        mDays.clear();
        mUser = UserHandle.USER_NULL;
    }

    void clear() {
        if (mUser == UserHandle.USER_NULL) return;
        mDays.clear();
        Secure.putStringForUser(mResolver, SETTING, null, mUser);
    }

    void recordScreenTransition(boolean interactive, LocalDateTime time) {
        if (mUser == UserHandle.USER_NULL) return;
        final int minute = time.getHour() * MINUTES_PER_HOUR + time.getMinute();
        final LocalDate date = time.toLocalDate();
        final Day day = mDays.getOrDefault(date, new Day(UNSAMPLED, DEFAULT_SLEEP));
        final Day next;
        if (interactive && minute >= 300 && minute < 600 && day.wake() == UNSAMPLED) {
            next = new Day(minute, day.sleep());
        } else if (!interactive && minute >= 1200 && minute < 1440) {
            next = new Day(day.wake(), minute);
        } else {
            return;
        }
        if (day.equals(next) && mDays.containsKey(date)) return;
        mDays.put(date, next);
        trim();
        final StringJoiner encoded = new StringJoiner(",");
        mDays.forEach((dateKey, sample) ->
                encoded.add(dateKey + ":" + sample.wake() + ":" + sample.sleep()));
        Secure.putStringForUser(mResolver, SETTING, encoded.toString(), mUser);
    }

    private void trim() {
        while (mDays.size() > MAX_DAYS) mDays.pollFirstEntry();
    }

    int adjustedMinute(int minute) {
        if (mDays.isEmpty()) return minute;
        if (minute >= 290 && minute <= 550) return minute - offset(true);
        if (minute >= 1020 && minute <= 1400) return minute - offset(false);
        return minute;
    }

    private int offset(boolean wake) {
        final int fallback = wake ? DEFAULT_WAKE : DEFAULT_SLEEP;
        int minutes = 0;
        for (Day day : mDays.values()) {
            minutes += wake ? (day.wake() == UNSAMPLED ? DEFAULT_WAKE : day.wake()) : day.sleep();
        }
        final int average = minutes / mDays.size();
        return Math.round(average / (float) MINUTES_PER_HOUR) * MINUTES_PER_HOUR - fallback;
    }
}

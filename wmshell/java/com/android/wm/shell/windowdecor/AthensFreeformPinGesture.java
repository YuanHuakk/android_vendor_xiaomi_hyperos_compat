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

/** Tracks the initiating pointer and evaluates the Athens floating-window pin gesture. */
final class AthensFreeformPinGesture {
    static final int SIDE_LEFT = 0;
    static final int SIDE_RIGHT = 1;

    private static final int NO_POINTER = -1;
    private static final int MAX_SAMPLES = 10;
    private static final long MIN_VELOCITY_SPAN_MS = 30;
    private static final long MAX_VELOCITY_SPAN_MS = 100;
    private static final long STALE_AFTER_MS = 200;

    // Athens 406 shell resources pin_corner_area and pin_outer_area/pin_side_area.
    private static final float CORNER_AREA_DP = 163.269989f;
    private static final float SIDE_AND_OUTER_AREA_DP = 145.449982f;
    private static final float STOP_SPEED_DP_PER_SECOND = 363.632812f;
    private static final float BUBBLE_HEIGHT_DP = 64;
    private static final float BUBBLE_GAP_DP = 35;

    static final class Target {
        final int side;
        final int centerY;

        private Target(int side, int centerY) {
            this.side = side;
            this.centerY = centerY;
        }
    }

    private final long[] mEventTimes = new long[MAX_SAMPLES];
    private final float[] mX = new float[MAX_SAMPLES];
    private final float[] mY = new float[MAX_SAMPLES];
    private int mPointerId = NO_POINTER;
    private int mSampleCount;
    private int mNextSample;

    int getPointerId() {
        return mPointerId;
    }

    void begin(int pointerId, long eventTime, float rawX, float rawY) {
        cancel();
        if (pointerId >= 0) {
            mPointerId = pointerId;
            record(pointerId, eventTime, rawX, rawY);
        }
    }

    /** Feeds raw display-local pixels with the monotonic event time in milliseconds. */
    void record(int pointerId, long eventTime, float rawX, float rawY) {
        if (mPointerId == NO_POINTER || pointerId != mPointerId) {
            return;
        }
        if (eventTime < 0 || !Float.isFinite(rawX) || !Float.isFinite(rawY)) {
            cancel();
            return;
        }
        if (mSampleCount != 0) {
            int last = recentIndex(0);
            long elapsed = eventTime - mEventTimes[last];
            if (elapsed < 0) {
                cancel();
                return;
            }
            if (elapsed == 0) {
                mX[last] = rawX;
                mY[last] = rawY;
                return;
            }
            if (elapsed > STALE_AFTER_MS) {
                mSampleCount = 0;
            }
        }
        mEventTimes[mNextSample] = eventTime;
        mX[mNextSample] = rawX;
        mY[mNextSample] = rawY;
        mNextSample = (mNextSample + 1) % MAX_SAMPLES;
        mSampleCount = Math.min(mSampleCount + 1, MAX_SAMPLES);
    }

    void cancel() {
        mPointerId = NO_POINTER;
        mSampleCount = 0;
        mNextSample = 0;
    }

    /**
     * Finishes a confirmed drag on the initiating pointer's UP and consumes the samples.
     * The stable bounds and returned center are in display-local pixels.
     */
    Target finish(int pointerId, long eventTime, float rawX, float rawY, boolean mini,
            int width, int height, float density, int stableTop, int stableBottom) {
        Target target = null;
        if (mPointerId != NO_POINTER && pointerId == mPointerId) {
            record(pointerId, eventTime, rawX, rawY);
            if (mSampleCount != 0) {
                int latest = recentIndex(0);
                int previous = recentIndex(1);
                int older = velocityAnchor(latest);
                target = selectTarget(rawX, rawY, velocity(mX, latest, previous, older),
                        velocity(mY, latest, previous, older), mini, width, height,
                        density, stableTop, stableBottom);
            }
        }
        cancel();
        return target;
    }

    private int recentIndex(int distance) {
        return (mNextSample + MAX_SAMPLES - 1 - distance) % MAX_SAMPLES;
    }

    private int velocityAnchor(int latest) {
        int oldestFresh = latest;
        for (int distance = 1; distance < mSampleCount; distance++) {
            int index = recentIndex(distance);
            long span = mEventTimes[latest] - mEventTimes[index];
            if (span > STALE_AFTER_MS) {
                break;
            }
            oldestFresh = index;
            if (span > MIN_VELOCITY_SPAN_MS && span < MAX_VELOCITY_SPAN_MS) {
                return index;
            }
        }
        return oldestFresh;
    }

    private float velocity(float[] positions, int latest, int previous, int older) {
        if (latest == older) {
            return 0;
        }
        float candidate = velocityBetween(positions, latest, older);
        long span = mEventTimes[latest] - mEventTimes[older];
        if (span <= MIN_VELOCITY_SPAN_MS || span >= MAX_VELOCITY_SPAN_MS) {
            return candidate;
        }
        float adjacent = velocityBetween(positions, latest, previous);
        // The original monitor keeps the faster component when the two estimates agree.
        if ((candidate > 0 && adjacent > 0 && adjacent > candidate)
                || (candidate < 0 && adjacent < 0 && adjacent < candidate)) {
            return adjacent;
        }
        return candidate;
    }

    private float velocityBetween(float[] positions, int latest, int older) {
        float seconds = (mEventTimes[latest] - mEventTimes[older]) / 1000f;
        return (float) (((double) positions[latest] - positions[older]) / seconds);
    }

    static Target selectTarget(float x, float y, float vx, float vy, boolean mini,
            int width, int height, float density, int stableTop, int stableBottom) {
        if (width <= 0 || height <= 0 || density <= 0 || !Float.isFinite(density)
                || !Float.isFinite(x) || !Float.isFinite(y)
                || !Float.isFinite(vx) || !Float.isFinite(vy)) {
            return null;
        }
        int sideArea = roundedPixels(SIDE_AND_OUTER_AREA_DP, density);
        int cornerArea = roundedPixels(CORNER_AREA_DP, density);
        boolean stopped = Math.sqrt(vx * vx + vy * vy)
                < roundedPixels(STOP_SPEED_DP_PER_SECOND, density);
        float projectedX = predict(x, vx, 1.2f);
        float projectedY = predict(y, vy, 1.2f);
        boolean outside = isProjectedOutside(x, y, projectedX, projectedY, width, height,
                mini ? 0 : sideArea, cornerArea);
        if (mini) {
            if (!(outside && Math.abs(vx) > Math.abs(vy))
                    && !(stopped && isOnSide(x, width, 0))) {
                return null;
            }
        } else if (stopped || (!outside
                && !(isSideRay(x, y, vx, vy, width, height)
                && isOnSide(projectedX, width, sideArea)))) {
            return null;
        }

        int bubbleHeight = roundedPixels(BUBBLE_HEIGHT_DP, density);
        int gap = roundedPixels(BUBBLE_GAP_DP, density);
        int top = Math.max(stableTop, gap);
        int bottom = Math.min(stableBottom, height - gap);
        if (bottom < top || bottom - top < bubbleHeight) {
            return null;
        }
        float friction = mini ? 1f : 3f;
        float targetX = predict(x, vx, friction);
        float targetY = y;
        if (!mini || !stopped) {
            targetY = projectOntoSide(x, y, targetX, predict(y, vy, friction), width);
        }
        int side = targetX > width / 2f ? SIDE_RIGHT : SIDE_LEFT;
        int bubbleTop = Math.round(Math.max(top, Math.min(targetY, bottom - bubbleHeight)));
        return new Target(side, bubbleTop + bubbleHeight / 2);
    }

    private static float predict(float position, float velocity, float friction) {
        return position + velocity / (4.2f * friction);
    }

    private static boolean isProjectedOutside(float x, float y, float projectedX,
            float projectedY, int width, int height, int outerArea, int cornerArea) {
        boolean outside = projectedX < -outerArea || projectedX > (float) width + outerArea
                || projectedY < -outerArea || projectedY > (float) height + outerArea;
        if (outside && (projectedY < 0 || projectedY > height)) {
            float edgeY = projectedY < 0 ? 0 : height;
            float deltaY = projectedY - y;
            float crossingX = deltaY == 0 ? x : x + (edgeY - y) * ((projectedX - x) / deltaY);
            return isOnSide(crossingX, width, cornerArea);
        }
        return outside;
    }

    private static boolean isSideRay(float x, float y, float vx, float vy, int width,
            int height) {
        float horizontal = vx >= 0 ? width - x : x;
        float vertical = vy >= 0 ? height - y : y;
        return Math.abs(vy / vx) <= vertical / horizontal;
    }

    private static float projectOntoSide(float x, float y, float projectedX, float projectedY,
            int width) {
        float deltaX = projectedX - x;
        if (deltaX == 0) {
            return projectedY;
        }
        float edgeX = deltaX > 0 ? width : 0;
        return y + (edgeX - x) * ((projectedY - y) / deltaX);
    }

    private static boolean isOnSide(float x, int width, int area) {
        return x < area || x > (float) width - area;
    }

    private static int roundedPixels(float dp, float density) {
        return Math.max(1, Math.round(dp * density));
    }
}

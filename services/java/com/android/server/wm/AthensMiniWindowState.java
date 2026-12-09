package com.android.server.wm;

/** A steady unrotated transform for the opt-in Athens freeform modes. */
record AthensMiniWindowState(float scale, float visualRadius, int rotation, int densityDpi,
        boolean normalFreeform) {
    static final float STOCK_SHORT_SIDE_RATIO = 0.25f;

    AthensMiniWindowState(float scale, float visualRadius, int rotation, int densityDpi) {
        this(scale, visualRadius, rotation, densityDpi, false);
    }

    static boolean isLegalGeometry(float scale, float radius, int left, int top, int right,
            int bottom, int displayWidth, int displayHeight, int safeLeft, int safeTop,
            int safeRight, int safeBottom) {
        return isLegalVisualGeometry(false, scale, radius, left, top, right, bottom,
                displayWidth, displayHeight, safeLeft, safeTop, safeRight, safeBottom);
    }

    static boolean isLegalVisualGeometry(boolean normalFreeform, float scale, float radius, int left,
            int top, int right, int bottom, int displayWidth, int displayHeight, int safeLeft,
            int safeTop, int safeRight, int safeBottom) {
        if (!(scale > 0f && scale < 1f) || !(radius >= 0f) || !Float.isFinite(radius)
                || displayWidth <= 0 || displayHeight <= 0 || right <= left || bottom <= top
                || safeRight <= safeLeft || safeBottom <= safeTop || left < safeLeft
                || top < safeTop) {
            return false;
        }

        // Use long differences so malformed logical bounds cannot wrap to a small crop.
        final long width = (long) right - left;
        final long height = (long) bottom - top;
        final long logicalLimit = Math.min(2L * Math.min(displayWidth, displayHeight),
                Integer.MAX_VALUE);
        if (width > logicalLimit || height > logicalLimit) {
            return false;
        }
        final double visualWidth = width * (double) scale;
        final double visualHeight = height * (double) scale;
        final double shortSide = Math.min(visualWidth, visualHeight);
        final float targetSide = Math.min(displayWidth, displayHeight) * STOCK_SHORT_SIDE_RATIO;
        return (normalFreeform || Math.abs(shortSide - targetSide) <= 1)
                // The 406 right edge rounds the origin toward the right by less than one pixel.
                && left + visualWidth <= safeRight + 1.0
                && top + visualHeight <= safeBottom + 1.0
                && radius <= shortSide / 2 && Float.isFinite(radius / scale);
    }

    boolean matchesDisplay(int newRotation, int newDensityDpi) {
        return rotation == newRotation && densityDpi == newDensityDpi;
    }

    record RecoveryBounds(int left, int top, int right, int bottom) {}

    static RecoveryBounds recoverFreeformBounds(int width, int height, int minWidth, int minHeight,
            int safeLeft, int safeTop, int safeRight, int safeBottom) {
        final int availableWidth = safeRight - safeLeft;
        final int availableHeight = safeBottom - safeTop;
        if (width <= 0 || height <= 0 || availableWidth <= 0 || availableHeight <= 0
                || minWidth > availableWidth || minHeight > availableHeight) {
            return null;
        }
        final double shrink = Math.min(1.0, Math.min(
                availableWidth / (double) width, availableHeight / (double) height));
        final int fittedWidth = Math.max(minWidth, Math.max(1, (int) (width * shrink)));
        final int fittedHeight = Math.max(minHeight, Math.max(1, (int) (height * shrink)));
        final int left = safeLeft + (availableWidth - fittedWidth) / 2;
        final int top = safeTop + (availableHeight - fittedHeight) / 2;
        return new RecoveryBounds(left, top, left + fittedWidth, top + fittedHeight);
    }

    int clampMoveOrigin(int origin, int logicalSize, int safeStart, int safeEnd) {
        final int maxOrigin = (int) Math.floor(safeEnd + 1d - logicalSize * (double) scale);
        return Math.max(safeStart, Math.min(origin, maxOrigin));
    }

    float localRadius(int width, int height) {
        final float radiusDp = normalFreeform ? 18f : 14f;
        final float radius = Math.max(visualRadius, radiusDp * densityDpi / 160f);
        return Math.min(radius / scale, Math.min(width, height) / 2f);
    }
}

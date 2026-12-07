package com.android.server.wm;

/** 406 regular_default freeform geometry using the server's stable display area. */
record AthensNormalFreeformGeometry(int left, int top, int right, int bottom, float scale) {
    static AthensNormalFreeformGeometry calculate(int displayLeft, int displayTop,
            int width, int height, int safeLeft, int safeTop, int safeRight, int safeBottom,
            float density, boolean appLandscape) {
        if (width <= 0 || height <= 0 || !(density > 0f) || !Float.isFinite(density)) {
            return null;
        }
        final boolean vertical = width <= height;
        final int edgeMargin = (int) (6f * density);
        final int left = Math.max(safeLeft, displayLeft + edgeMargin);
        final int top = Math.max(safeTop, displayTop + (vertical ? 0 : edgeMargin));
        final int right = Math.min(safeRight, displayLeft + width - edgeMargin);
        final int bottom = Math.min(safeBottom, displayTop + height);
        if (right <= left || bottom <= top) {
            return null;
        }

        final int shortSide = Math.min(width, height);
        final int longSide = Math.max(width, height);
        final float aspect = appLandscape ? 1.6f : (vertical ? 0.625f : 0.6667f);
        final float possibleWidth = appLandscape ? shortSide * aspect : shortSide;
        final float possibleHeight = appLandscape ? shortSide : shortSide / aspect;
        final int logicalWidth = Math.round(possibleWidth);
        final int logicalHeight = Math.round(possibleHeight);
        final float initialScale = appLandscape ? 0.5899f : (vertical ? 0.7f : 0.6102f);
        final float scale = Math.min(initialScale, Math.min((float) (right - left) / logicalWidth,
                (float) (bottom - top) / logicalHeight));
        final int leftOffset = vertical ? (int) Math.ceil((shortSide - possibleWidth * scale) / 2f)
                : (int) (longSide * 0.026f);
        final int topOffset = vertical ? (int) (longSide * 0.109f)
                : (int) ((shortSide - possibleHeight * scale) / 2f);
        final int x = Math.max(left,
                Math.min(displayLeft + leftOffset, right - (int) (logicalWidth * scale)));
        final int y = Math.max(top,
                Math.min(displayTop + topOffset, bottom - (int) (logicalHeight * scale)));
        return new AthensNormalFreeformGeometry(x, y, x + logicalWidth, y + logicalHeight, scale);
    }
}

package com.fcmawake.agent;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;

public final class GestureInjector {
    private GestureInjector() {}

    public static void tapNormalized(
            AccessibilityService service,
            float xRatio,
            float yRatio,
            int screenWidth,
            int screenHeight
    ) {
        if (service == null || screenWidth <= 0 || screenHeight <= 0) return;

        float x = Math.max(0f, Math.min(screenWidth - 1f, xRatio * screenWidth));
        float y = Math.max(0f, Math.min(screenHeight - 1f, yRatio * screenHeight));

        Path path = new Path();
        path.moveTo(x, y);

        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0L, 60L);

        GestureDescription.Builder builder = new GestureDescription.Builder();
        builder.addStroke(stroke);
        service.dispatchGesture(builder.build(), null, null);
    }

    public static void swipeNormalized(
            AccessibilityService service,
            float startXRatio,
            float startYRatio,
            float endXRatio,
            float endYRatio,
            int screenWidth,
            int screenHeight,
            long durationMs
    ) {
        if (service == null || screenWidth <= 0 || screenHeight <= 0) return;

        float sx = Math.max(0f, Math.min(screenWidth - 1f, startXRatio * screenWidth));
        float sy = Math.max(0f, Math.min(screenHeight - 1f, startYRatio * screenHeight));
        float ex = Math.max(0f, Math.min(screenWidth - 1f, endXRatio * screenWidth));
        float ey = Math.max(0f, Math.min(screenHeight - 1f, endYRatio * screenHeight));

        Path path = new Path();
        path.moveTo(sx, sy);
        path.lineTo(ex, ey);

        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0L, Math.max(80L, durationMs));

        GestureDescription.Builder builder = new GestureDescription.Builder();
        builder.addStroke(stroke);
        service.dispatchGesture(builder.build(), null, null);
    }
}

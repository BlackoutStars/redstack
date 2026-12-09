package com.fcmawake.agent;

import android.accessibilityservice.AccessibilityService;
import android.util.DisplayMetrics;
import android.view.accessibility.AccessibilityEvent;

public class RemoteInputAccessibilityService extends AccessibilityService {
    private static volatile RemoteInputAccessibilityService instance;

    public static RemoteInputAccessibilityService getInstance() {
        return instance;
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Gesture-only service; no event polling needed
    }

    @Override
    public void onInterrupt() {
        // Required override
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (instance == this) {
            instance = null;
        }
    }

    public void handleTap(float xRatio, float yRatio) {
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        GestureInjector.tapNormalized(this, xRatio, yRatio, metrics.widthPixels, metrics.heightPixels);
    }

    public void handleSwipe(float sx, float sy, float ex, float ey, long durationMs) {
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        GestureInjector.swipeNormalized(
                this, sx, sy, ex, ey, metrics.widthPixels, metrics.heightPixels, durationMs
        );
    }
}

package com.mansai.brawl;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.graphics.Point;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

public class MansAccessibilityService extends AccessibilityService {
    private static volatile MansAccessibilityService instance;
    @Override protected void onServiceConnected() { super.onServiceConnected(); instance = this; }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}
    @Override public void onInterrupt() {}
    @Override public void onDestroy() { if (instance == this) instance = null; super.onDestroy(); }
    public static boolean isConnected() { return instance != null; }

    public static boolean moveJoystick(float directionX, float directionY, long durationMs) {
        MansAccessibilityService service = instance;
        if (service == null || android.os.Build.VERSION.SDK_INT < 24) return false;
        Point size = new Point();
        WindowManager wm = (WindowManager) service.getSystemService(WINDOW_SERVICE);
        Display display = wm.getDefaultDisplay();
        display.getRealSize(size);
        float startX = size.x * 0.17f, startY = size.y * 0.78f;
        float radius = Math.min(size.x, size.y) * 0.12f;
        float length = (float)Math.sqrt(directionX * directionX + directionY * directionY);
        if (length < 0.1f) return false;
        float endX = startX + directionX / length * radius * 0.78f;
        float endY = startY + directionY / length * radius * 0.78f;
        Path path = new Path(); path.moveTo(startX, startY); path.lineTo(endX, endY);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, Math.max(180, Math.min(450, durationMs))))
                .build();
        return service.dispatchGesture(gesture, null, null);
    }
}
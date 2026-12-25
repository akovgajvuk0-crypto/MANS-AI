package com.mansai.brawl;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;

import java.nio.ByteBuffer;

public class ScreenCaptureService extends Service {
    private static final String CHANNEL = "mansai_capture";
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread thread;
    private Handler handler;
    private long lastAnalysis, lastDodge;
    private float previousX = -1, previousY = -1;
    private long previousTime;
    private int dodgeSide = 1;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        createChannel();
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        startForeground(7, nb.setContentTitle("MANS-AI анализирует экран")
                .setContentText("Экспериментальное распознавание угроз")
                .setSmallIcon(android.R.drawable.ic_menu_search).setOngoing(true).build());

        if (intent == null || !intent.hasExtra("data")) { stopSelf(); return START_NOT_STICKY; }
        int resultCode = intent.getIntExtra("resultCode", 0);
        Intent data = intent.getParcelableExtra("data");
        MediaProjectionManager manager = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        projection = manager.getMediaProjection(resultCode, data);
        if (projection == null) { stopSelf(); return START_NOT_STICKY; }

        thread = new HandlerThread("MansAiCapture");
        thread.start();
        handler = new Handler(thread.getLooper());
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { stopSelf(); }
        }, handler);

        int width = getResources().getDisplayMetrics().widthPixels;
        int height = getResources().getDisplayMetrics().heightPixels;
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
        reader.setOnImageAvailableListener(this::analyzeFrame, handler);
        display = projection.createVirtualDisplay("MANS-AI", width, height,
                getResources().getDisplayMetrics().densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.getSurface(), null, handler);
        getSharedPreferences("mansai", MODE_PRIVATE).edit().putString("analysis",
                "Захват активен. Ожидание движущихся угроз...").apply();
        return START_NOT_STICKY;
    }

    private void analyzeFrame(ImageReader source) {
        Image image = null;
        try {
            image = source.acquireLatestImage();
            if (image == null) return;
            long now = System.currentTimeMillis();
            if (now - lastAnalysis < 100) return;
            lastAnalysis = now;

            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int pixelStride = plane.getPixelStride(), rowStride = plane.getRowStride();
            int width = image.getWidth(), height = image.getHeight();
            long sumX = 0, sumY = 0;
            int hits = 0;
            int stepX = Math.max(2, width / 180), stepY = Math.max(2, height / 180);

            // Sample the central play area, excluding the lower HUD and joystick.
            for (int y = (int)(height * 0.08f); y < height * 0.82f; y += stepY) {
                for (int x = (int)(width * 0.08f); x < width * 0.92f; x += stepX) {
                    int index = y * rowStride + x * pixelStride;
                    if (index + 2 >= buffer.limit()) continue;
                    int r = buffer.get(index) & 255;
                    int g = buffer.get(index + 1) & 255;
                    int b = buffer.get(index + 2) & 255;
                    if (r > 185 && r > g * 1.45f && r > b * 1.30f && g < 135) {
                        hits++; sumX += x; sumY += y;
                    }
                }
            }

            String status = "Красные точки: " + hits + "\n";
            if (hits >= 18) {
                float cx = (float)sumX / hits, cy = (float)sumY / hits;
                boolean threat = false;
                float dodgeX = 0, dodgeY = 0;
                if (previousX >= 0 && now > previousTime) {
                    float dt = Math.max(0.001f, (now - previousTime) / 1000f);
                    float vx = (cx - previousX) / dt;
                    float vy = (cy - previousY) / dt;
                    float px = width * 0.5f - cx;
                    float py = height * 0.48f - cy;
                    float speed2 = vx * vx + vy * vy;
                    if (speed2 > 90000f) {
                        float t = (px * vx + py * vy) / speed2;
                        if (t > 0.05f && t < 0.65f) {
                            float missX = px - vx * t, missY = py - vy * t;
                            float miss = (float)Math.sqrt(missX * missX + missY * missY);
                            if (miss < Math.min(width, height) * 0.15f) {
                                threat = true;
                                float inv = 1f / (float)Math.sqrt(speed2);
                                dodgeX = -vy * inv * dodgeSide;
                                dodgeY = vx * inv * dodgeSide;
                                dodgeSide *= -1;
                            }
                        }
                    }
                }
                previousX = cx; previousY = cy; previousTime = now;
                status += threat ? "Возможная траектория пересекает игрока." : "Движение угрозы не подтверждено.";
                if (threat && now - lastDodge > 850 &&
                        getSharedPreferences("mansai", MODE_PRIVATE).getBoolean("auto_enabled", false)) {
                    lastDodge = now;
                    boolean sent = MansAccessibilityService.moveJoystick(dodgeX, dodgeY, 260);
                    status += sent ? "\nКоманда уклонения отправлена." : "\nНет службы управления: включи её в настройках Android.";
                }
            } else {
                previousX = -1; previousY = -1; previousTime = 0;
                status += "Явная красная угроза не найдена.";
            }
            getSharedPreferences("mansai", MODE_PRIVATE).edit().putString("analysis", status).apply();
        } catch (Exception e) {
            getSharedPreferences("mansai", MODE_PRIVATE).edit()
                    .putString("analysis", "Ошибка анализа: " + e.getClass().getSimpleName()).apply();
        } finally {
            if (image != null) image.close();
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "MANS-AI screen analysis", NotificationManager.IMPORTANCE_LOW);
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    @Override public void onDestroy() {
        getSharedPreferences("mansai", MODE_PRIVATE).edit().putBoolean("auto_enabled", false).apply();
        if (display != null) display.release();
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        if (thread != null) thread.quitSafely();
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
}
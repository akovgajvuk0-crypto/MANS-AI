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
import java.util.ArrayList;
import java.util.List;

public class ScreenCaptureService extends Service {
    private static final String CHANNEL = "mansai_capture";
    private static final int GRID_W = 240;
    private static final int GRID_H = 120;

    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread thread;
    private Handler handler;
    private long lastAnalysis;
    private long lastDodge;
    private List<Blob> previousBlobs = new ArrayList<>();

    private static class Blob {
        final float x, y;
        final int area;
        Blob(float x, float y, int area) {
            this.x = x;
            this.y = y;
            this.area = area;
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        createChannel();
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        startForeground(7, nb.setContentTitle("MANS-AI анализирует экран")
                .setContentText("Поиск движущихся объектов")
                .setSmallIcon(android.R.drawable.ic_menu_search).setOngoing(true).build());

        if (intent == null || !intent.hasExtra("data")) {
            stopSelf();
            return START_NOT_STICKY;
        }
        int resultCode = intent.getIntExtra("resultCode", 0);
        Intent data = intent.getParcelableExtra("data");
        MediaProjectionManager manager =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        projection = manager.getMediaProjection(resultCode, data);
        if (projection == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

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
                getResources().getDisplayMetrics().densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.getSurface(), null, handler);

        getSharedPreferences("mansai", MODE_PRIVATE).edit()
                .putString("analysis", "Захват активен. Поиск движущихся объектов...")
                .apply();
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
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int width = image.getWidth();
            int height = image.getHeight();
            int sx = Math.max(1, width / GRID_W);
            int sy = Math.max(1, height / GRID_H);

            boolean[][] mask = new boolean[GRID_H][GRID_W];
            for (int gy = 5; gy < GRID_H - 18; gy++) {
                int y = gy * sy;
                for (int gx = 4; gx < GRID_W - 4; gx++) {
                    int x = gx * sx;
                    int index = y * rowStride + x * pixelStride;
                    if (index + 2 >= buffer.limit()) continue;
                    int r = buffer.get(index) & 255;
                    int g = buffer.get(index + 1) & 255;
                    int b = buffer.get(index + 2) & 255;
                    // Red/orange pixels only; large stationary regions are filtered below.
                    mask[gy][gx] = r > 185 && r > g * 1.45f
                            && r > b * 1.30f && g < 145;
                }
            }

            List<Blob> blobs = findBlobs(mask, sx, sy);
            boolean threat = false;
            float bestTime = Float.MAX_VALUE;
            float dodgeX = 0f, dodgeY = 0f;
            float playerX = width * 0.5f;
            float playerY = height * 0.50f;
            float dangerRadius = Math.min(width, height) * 0.12f;
            float dt = Math.max(0.10f, (now - lastAnalysis + 100) / 1000f);

            boolean[] usedPrevious = new boolean[previousBlobs.size()];
            for (Blob blob : blobs) {
                int bestIndex = -1;
                float bestDistance = Float.MAX_VALUE;
                for (int i = 0; i < previousBlobs.size(); i++) {
                    if (usedPrevious[i]) continue;
                    Blob old = previousBlobs.get(i);
                    float dx = blob.x - old.x;
                    float dy = blob.y - old.y;
                    float distance = (float) Math.sqrt(dx * dx + dy * dy);
                    if (distance < bestDistance && distance < Math.min(width, height) * 0.10f) {
                        bestDistance = distance;
                        bestIndex = i;
                    }
                }
                if (bestIndex < 0) continue;
                usedPrevious[bestIndex] = true;

                Blob old = previousBlobs.get(bestIndex);
                float vx = (blob.x - old.x) / dt;
                float vy = (blob.y - old.y) / dt;
                float speed2 = vx * vx + vy * vy;
                if (speed2 < 40000f) continue; // Ignore slow animation and stationary robots.

                float rx = playerX - blob.x;
                float ry = playerY - blob.y;
                float toward = rx * vx + ry * vy;
                if (toward <= 0f) continue; // Object must be moving toward the player.

                float t = toward / speed2;
                if (t < 0.06f || t > 0.75f || t >= bestTime) continue;

                float missX = rx - vx * t;
                float missY = ry - vy * t;
                float miss = (float) Math.sqrt(missX * missX + missY * missY);
                if (miss > dangerRadius) continue;

                bestTime = t;
                threat = true;
                // Move perpendicular to the incoming trajectory.
                float inv = 1f / (float) Math.sqrt(speed2);
                float side = (missX * (-vy) + missY * vx) >= 0f ? -1f : 1f;
                dodgeX = (-vy * inv) * side;
                dodgeY = (vx * inv) * side;
            }

            previousBlobs = blobs;
            String status = "Движущиеся объекты: " + blobs.size() + "\n";
            if (threat) {
                status += "Опасная траектория обнаружена. До игрока: "
                        + String.format(java.util.Locale.US, "%.2f", bestTime) + " с.";
                if (now - lastDodge > 500
                        && getSharedPreferences("mansai", MODE_PRIVATE)
                        .getBoolean("auto_enabled", false)) {
                    lastDodge = now;
                    boolean sent = MansAccessibilityService.moveJoystick(dodgeX, dodgeY, 300);
                    status += sent ? "\nКоманда уклонения отправлена."
                            : "\nНет службы управления: включи её в настройках Android.";
                }
            } else {
                status += "Опасная движущаяся цель не обнаружена.";
            }
            getSharedPreferences("mansai", MODE_PRIVATE).edit()
                    .putString("analysis", status).apply();
        } catch (Exception e) {
            getSharedPreferences("mansai", MODE_PRIVATE).edit()
                    .putString("analysis", "Ошибка анализа: " + e.getClass().getSimpleName()).apply();
        } finally {
            if (image != null) image.close();
        }
    }

    private List<Blob> findBlobs(boolean[][] mask, int sx, int sy) {
        List<Blob> result = new ArrayList<>();
        boolean[][] seen = new boolean[GRID_H][GRID_W];
        int[] qx = new int[GRID_W * GRID_H];
        int[] qy = new int[GRID_W * GRID_H];

        for (int y = 5; y < GRID_H - 18; y++) {
            for (int x = 4; x < GRID_W - 4; x++) {
                if (!mask[y][x] || seen[y][x]) continue;
                int head = 0, tail = 0;
                qx[tail] = x;
                qy[tail++] = y;
                seen[y][x] = true;
                long sumX = 0, sumY = 0;
                int area = 0;

                while (head < tail) {
                    int cx = qx[head];
                    int cy = qy[head++];
                    sumX += cx;
                    sumY += cy;
                    area++;
                    for (int oy = -1; oy <= 1; oy++) {
                        for (int ox = -1; ox <= 1; ox++) {
                            if (ox == 0 && oy == 0) continue;
                            int nx = cx + ox, ny = cy + oy;
                            if (nx < 4 || nx >= GRID_W - 4 || ny < 5
                                    || ny >= GRID_H - 18 || seen[ny][nx] || !mask[ny][nx]) continue;
                            seen[ny][nx] = true;
                            qx[tail] = nx;
                            qy[tail++] = ny;
                        }
                    }
                }

                // Tiny isolated noise and large robot/body clusters are not projectiles.
                if (area >= 2 && area <= 32) {
                    float px = (sumX / (float) area) * sx;
                    float py = (sumY / (float) area) * sy;
                    result.add(new Blob(px, py, area));
                }
            }
        }
        return result;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL,
                    "MANS-AI screen analysis", NotificationManager.IMPORTANCE_LOW);
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    @Override public void onDestroy() {
        getSharedPreferences("mansai", MODE_PRIVATE).edit()
                .putBoolean("auto_enabled", false).apply();
        if (display != null) display.release();
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        if (thread != null) thread.quitSafely();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
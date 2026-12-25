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
    private static final int GRID_W = 240, GRID_H = 120;
    private static final float MIN_SPEED = 650f;
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread thread;
    private Handler handler;
    private long lastAnalysis, lastDodge;
    private List<Blob> previousBlobs = new ArrayList<>();
    private int consecutiveThreatFrames = 0;
    private float pendingX, pendingY, pendingTime;

    private static class Blob {
        final float x, y;
        Blob(float x, float y) { this.x = x; this.y = y; }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        createChannel();
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        startForeground(7, nb.setContentTitle("MANS-AI анализирует экран")
                .setContentText("Ожидание подтверждённой угрозы")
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
                getResources().getDisplayMetrics().densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, handler);
        getSharedPreferences("mansai", MODE_PRIVATE).edit()
                .putString("analysis", "Захват активен. Ожидание подтверждённой угрозы...")
                .apply();
        return START_NOT_STICKY;
    }

    private void analyzeFrame(ImageReader source) {
        Image image = null;
        try {
            image = source.acquireLatestImage();
            if (image == null) return;
            long now = System.currentTimeMillis();
            if (now - lastAnalysis < 90) return;
            float dt = lastAnalysis == 0 ? 0.1f : Math.max(0.06f, Math.min(0.25f, (now - lastAnalysis) / 1000f));
            lastAnalysis = now;

            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int pixelStride = plane.getPixelStride(), rowStride = plane.getRowStride();
            int width = image.getWidth(), height = image.getHeight();
            int sx = Math.max(1, width / GRID_W), sy = Math.max(1, height / GRID_H);
            boolean[][] mask = new boolean[GRID_H][GRID_W];

            for (int gy = 5; gy < GRID_H - 18; gy++) {
                int y = gy * sy;
                for (int gx = 4; gx < GRID_W - 4; gx++) {
                    int index = y * rowStride + gx * sx * pixelStride;
                    if (index + 2 >= buffer.limit()) continue;
                    int r = buffer.get(index) & 255, g = buffer.get(index + 1) & 255,
                            b = buffer.get(index + 2) & 255;
                    mask[gy][gx] = r > 205 && r > g * 1.65f && r > b * 1.45f && g < 125;
                }
            }

            List<Blob> blobs = findBlobs(mask, sx, sy);
            boolean[] used = new boolean[previousBlobs.size()];
            boolean threatCandidate = false;
            float bestTime = Float.MAX_VALUE, dodgeX = 0, dodgeY = 0;
            float playerX = width * 0.5f, playerY = height * 0.50f;
            float dangerRadius = Math.min(width, height) * 0.085f;

            for (Blob blob : blobs) {
                int match = -1;
                float minDist = Float.MAX_VALUE;
                for (int i = 0; i < previousBlobs.size(); i++) {
                    if (used[i]) continue;
                    Blob old = previousBlobs.get(i);
                    float dx = blob.x - old.x, dy = blob.y - old.y;
                    float dist = (float) Math.hypot(dx, dy);
                    if (dist < minDist && dist < Math.min(width, height) * 0.035f) {
                        minDist = dist; match = i;
                    }
                }
                if (match < 0) continue;
                used[match] = true;
                Blob old = previousBlobs.get(match);
                float vx = (blob.x - old.x) / dt, vy = (blob.y - old.y) / dt;
                float speed = (float) Math.hypot(vx, vy);
                if (speed < MIN_SPEED) continue;

                float rx = playerX - blob.x, ry = playerY - blob.y;
                float speed2 = vx * vx + vy * vy;
                float toward = rx * vx + ry * vy;
                if (toward <= 0) continue;
                float t = toward / speed2;
                if (t < 0.08f || t > 0.55f || t >= bestTime) continue;
                float missX = rx - vx * t, missY = ry - vy * t;
                if (Math.hypot(missX, missY) > dangerRadius) continue;

                bestTime = t;
                threatCandidate = true;
                float inv = 1f / speed;
                float side = (missX * (-vy) + missY * vx) >= 0 ? -1f : 1f;
                dodgeX = (-vy * inv) * side;
                dodgeY = (vx * inv) * side;
            }

            previousBlobs = blobs;
            if (threatCandidate) {
                consecutiveThreatFrames++;
                pendingX = dodgeX;
                pendingY = dodgeY;
                pendingTime = bestTime;
            } else {
                consecutiveThreatFrames = 0;
            }

            boolean confirmed = consecutiveThreatFrames >= 3;
            String status = "Мелкие красные объекты: " + blobs.size() + "\n";
            if (confirmed) {
                status += "Угроза подтверждена (" + consecutiveThreatFrames + " кадра), до игрока: "
                        + String.format(java.util.Locale.US, "%.2f", pendingTime) + " с.";
                if (now - lastDodge > 650
                        && getSharedPreferences("mansai", MODE_PRIVATE).getBoolean("auto_enabled", false)) {
                    boolean sent = MansAccessibilityService.moveJoystick(pendingX, pendingY, 220);
                    if (sent) lastDodge = now;
                    status += sent ? "\nКороткая команда уклонения отправлена."
                            : "\nНет службы управления. Включи MANS-AI в специальных возможностях.";
                }
            } else if (threatCandidate) {
                status += "Кандидат угрозы. Жду подтверждения (" + consecutiveThreatFrames + "/3). Джойстик не трогаю.";
            } else {
                status += "Угроза не подтверждена. Джойстик не трогаю.";
            }

            getSharedPreferences("mansai", MODE_PRIVATE).edit().putString("analysis", status).apply();
        } catch (Exception e) {
            consecutiveThreatFrames = 0;
            getSharedPreferences("mansai", MODE_PRIVATE).edit()
                    .putString("analysis", "Ошибка анализа: " + e.getClass().getSimpleName()).apply();
        } finally {
            if (image != null) image.close();
        }
    }

    private List<Blob> findBlobs(boolean[][] mask, int sx, int sy) {
        List<Blob> result = new ArrayList<>();
        boolean[][] seen = new boolean[GRID_H][GRID_W];
        int[] qx = new int[GRID_W * GRID_H], qy = new int[GRID_W * GRID_H];
        for (int y = 5; y < GRID_H - 18; y++) {
            for (int x = 4; x < GRID_W - 4; x++) {
                if (!mask[y][x] || seen[y][x]) continue;
                int head = 0, tail = 0;
                qx[tail] = x; qy[tail++] = y; seen[y][x] = true;
                long sumX = 0, sumY = 0;
                int area = 0, minX = x, maxX = x, minY = y, maxY = y;
                while (head < tail) {
                    int cx = qx[head], cy = qy[head++];
                    sumX += cx; sumY += cy; area++;
                    minX = Math.min(minX, cx); maxX = Math.max(maxX, cx);
                    minY = Math.min(minY, cy); maxY = Math.max(maxY, cy);
                    for (int oy = -1; oy <= 1; oy++) for (int ox = -1; ox <= 1; ox++) {
                        if (ox == 0 && oy == 0) continue;
                        int nx = cx + ox, ny = cy + oy;
                        if (nx < 4 || nx >= GRID_W - 4 || ny < 5 || ny >= GRID_H - 18
                                || seen[ny][nx] || !mask[ny][nx]) continue;
                        seen[ny][nx] = true; qx[tail] = nx; qy[tail++] = ny;
                    }
                }
                int boxW = maxX - minX + 1, boxH = maxY - minY + 1;
                // Keep compact projectile-like blobs only; reject wide health bars and robot bodies.
                if (area >= 3 && area <= 14 && boxW <= 5 && boxH <= 5) {
                    result.add(new Blob((sumX / (float) area) * sx, (sumY / (float) area) * sy));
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
        getSharedPreferences("mansai", MODE_PRIVATE).edit().putBoolean("auto_enabled", false).apply();
        if (display != null) display.release();
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        if (thread != null) thread.quitSafely();
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
}
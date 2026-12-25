package com.mansai.brawl;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.graphics.ImageFormat;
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
    private long lastAnalysis;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        createChannel();
        Notification.Builder notificationBuilder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        Notification notification = notificationBuilder
                .setContentTitle("MANS-AI анализирует экран")
                .setContentText("Нажмите, чтобы вернуться в приложение")
                .setSmallIcon(android.R.drawable.ic_menu_search)
                .setOngoing(true).build();
        startForeground(7, notification);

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
            @Override public void onStop() {
                stopSelf();
            }
        }, handler);
        int width = getResources().getDisplayMetrics().widthPixels;
        int height = getResources().getDisplayMetrics().heightPixels;
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        reader.setOnImageAvailableListener(this::analyzeFrame, handler);
        display = projection.createVirtualDisplay("MANS-AI", width, height,
                getResources().getDisplayMetrics().densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.getSurface(), null, handler);
        return START_NOT_STICKY;
    }

    private void analyzeFrame(ImageReader source) {
        Image image = null;
        try {
            image = source.acquireLatestImage();
            if (image == null) return;
            long now = System.currentTimeMillis();
            if (now - lastAnalysis < 500) return;
            lastAnalysis = now;
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int width = image.getWidth(), height = image.getHeight();
            int hits = 0;
            int stepX = Math.max(1, width / 160), stepY = Math.max(1, height / 160);
            for (int y = stepY; y < height; y += stepY) {
                for (int x = stepX; x < width; x += stepX) {
                    int index = y * rowStride + x * pixelStride;
                    if (index + 2 >= buffer.limit()) continue;
                    int r = buffer.get(index) & 255;
                    int g = buffer.get(index + 1) & 255;
                    int b = buffer.get(index + 2) & 255;
                    if (r > 175 && r > g * 1.35 && r > b * 1.20 && g < 145) hits++;
                }
            }
            String level = hits > 90 ? "много красных пикселей" : hits > 25 ? "обнаружены красные области" : "явная красная область не найдена";
            String result = level + "\nСэмплы: " + hits + "\nЭто не подтверждение атаки — требуется проверка траектории.";
            getSharedPreferences("mansai", MODE_PRIVATE).edit().putString("analysis", result).apply();
        } catch (Exception ignored) {
            getSharedPreferences("mansai", MODE_PRIVATE).edit().putString("analysis", "Ошибка анализа кадра").apply();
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
        if (display != null) display.release();
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        if (thread != null) thread.quitSafely();
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
}

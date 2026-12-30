package com.mansai.brawl;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.view.Display;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class ScreenCaptureService extends Service {
    private static final String CHANNEL = "mansai_capture";
    private static final int GRID_W = 384, GRID_H = 216;
    private static final float MIN_SPEED = 35f;

    // Reuse frame-analysis buffers. Reallocating these 384x216 grids and BFS
    // queues for every frame creates avoidable garbage collection pressure.
    private final byte[][] colorMask = new byte[GRID_H][GRID_W];
    private final boolean[][] greenMask = new boolean[GRID_H][GRID_W];
    private final boolean[][] blobSeen = new boolean[GRID_H][GRID_W];
    private final int[] blobQueueX = new int[GRID_W * GRID_H];
    private final int[] blobQueueY = new int[GRID_W * GRID_H];

    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread thread;
    private Handler handler;
    private DisplayManager displayManager;
    private DisplayManager.DisplayListener displayListener;
    private int captureWidth, captureHeight, captureRotation = -1, captureDensityDpi;
    private long lastOrientationWarning;
    private long lastAnalysis, lastDodge;
    private float trackedPlayerX, trackedPlayerY;
    // Estimate the player's own movement so collision prediction uses relative motion.
    private float trackedPlayerVx, trackedPlayerVy;
    private float lastDetectedPlayerX, lastDetectedPlayerY;
    private long lastPlayerMotionSample;
    private boolean hasPlayerMotionSample;
    private long playerAnchorLastSeen;
    private boolean hasPlayerAnchor;
    private List<Blob> previousBlobs = new ArrayList<>();
    private int sameThreatFrames = 0;
    private int missedThreatFrames = 0;
    private float threatX, threatY, threatVx, threatVy, threatTime;
    private float lockedDodgeX, lockedDodgeY;
    private long dodgeLockUntil;
    private boolean dodgeSentForThreat;
    private int threatColorClass;

    private static class Blob {
        final float x, y;
        final int area;
        final int boxW, boxH;
        final int colorClass;
        Blob(float x, float y, int area, int boxW, int boxH, int colorClass) {
            this.x = x; this.y = y; this.area = area;
            this.boxW = boxW; this.boxH = boxH;
            this.colorClass = colorClass;
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        createChannel();
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        startForeground(7, nb.setContentTitle("MANS-AI анализирует экран")
                .setContentText("Ожидание движущихся снарядов")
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

        displayManager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        Display physicalDisplay = displayManager != null
                ? displayManager.getDisplay(Display.DEFAULT_DISPLAY) : null;
        Point realSize = new Point();
        if (physicalDisplay != null) physicalDisplay.getRealSize(realSize);
        int width = realSize.x > 0 ? realSize.x : getResources().getDisplayMetrics().widthPixels;
        int height = realSize.y > 0 ? realSize.y : getResources().getDisplayMetrics().heightPixels;
        captureDensityDpi = getResources().getDisplayMetrics().densityDpi;
        captureWidth = width;
        captureHeight = height;
        captureRotation = physicalDisplay != null ? physicalDisplay.getRotation() : -1;
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
        reader.setOnImageAvailableListener(this::analyzeFrame, handler);
        display = projection.createVirtualDisplay("MANS-AI", width, height,
                captureDensityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.getSurface(), null, handler);

        // The app UI is portrait, but Brawl Stars rotates the physical display
        // to landscape. Rebuild the mirrored surface when that rotation happens.
        displayListener = new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int displayId) {}
            @Override public void onDisplayRemoved(int displayId) {}
            @Override public void onDisplayChanged(int displayId) {
                if (displayId == Display.DEFAULT_DISPLAY && handler != null) {
                    handler.post(ScreenCaptureService.this::updateCaptureDisplay);
                }
            }
        };
        if (displayManager != null) displayManager.registerDisplayListener(displayListener, handler);
        resetTracking();
        getSharedPreferences("mansai", MODE_PRIVATE).edit()
                .putString("analysis", "Захват активен. Сканирование цветных движущихся объектов...")
                .apply();
        return START_NOT_STICKY;
    }

    private void updateCaptureDisplay() {
        if (displayManager == null || display == null || handler == null) return;
        Display physicalDisplay = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
        if (physicalDisplay == null) return;

        Point realSize = new Point();
        physicalDisplay.getRealSize(realSize);
        int width = Math.max(1, realSize.x);
        int height = Math.max(1, realSize.y);
        int rotation = physicalDisplay.getRotation();
        int densityDpi = getResources().getDisplayMetrics().densityDpi;
        boolean sizeChanged = width != captureWidth || height != captureHeight
                || densityDpi != captureDensityDpi;
        boolean rotationChanged = rotation != captureRotation;
        if (!sizeChanged && !rotationChanged) return;

        if (sizeChanged) {
            ImageReader oldReader = reader;
            ImageReader newReader = ImageReader.newInstance(
                    width, height, PixelFormat.RGBA_8888, 3);
            newReader.setOnImageAvailableListener(this::analyzeFrame, handler);
            reader = newReader;
            display.resize(width, height, densityDpi);
            display.setSurface(newReader.getSurface());
            if (oldReader != null) {
                oldReader.setOnImageAvailableListener(null, null);
                oldReader.close();
            }
            captureWidth = width;
            captureHeight = height;
            captureDensityDpi = densityDpi;
        }

        captureRotation = rotation;
        lastAnalysis = 0;
        resetTracking();
        getSharedPreferences("mansai", MODE_PRIVATE).edit()
                .putString("analysis", "Поворот экрана обнаружен. Захват перестроен: "
                        + width + "×" + height + ". Жду устойчивую картинку игры.")
                .apply();
    }

    private void resetTracking() {
        previousBlobs.clear();
        sameThreatFrames = 0;
        missedThreatFrames = 0;
        threatX = threatY = threatVx = threatVy = threatTime = 0;
        lockedDodgeX = lockedDodgeY = 0;
        dodgeLockUntil = 0;
        dodgeSentForThreat = false;
        threatColorClass = 0;
        trackedPlayerX = trackedPlayerY = 0;
        trackedPlayerVx = trackedPlayerVy = 0;
        lastDetectedPlayerX = lastDetectedPlayerY = 0;
        lastPlayerMotionSample = 0;
        hasPlayerMotionSample = false;
        playerAnchorLastSeen = 0;
        hasPlayerAnchor = false;
    }

    private void analyzeFrame(ImageReader source) {
        Image image = null;
        try {
            image = source.acquireLatestImage();
            if (image == null) return;
            long now = System.currentTimeMillis();
            if (now - lastAnalysis < 75) return;
            float dt = lastAnalysis == 0 ? 0.10f
                    : Math.max(0.055f, Math.min(0.22f, (now - lastAnalysis) / 1000f));
            lastAnalysis = now;

            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int pixelStride = plane.getPixelStride(), rowStride = plane.getRowStride();
            int width = image.getWidth(), height = image.getHeight();
            // The game is landscape. Do not issue joystick commands while the
            // mirrored display is still in the portrait app orientation.
            if (width < height * 1.15f) {
                resetTracking();
                if (now - lastOrientationWarning > 900) {
                    lastOrientationWarning = now;
                    getSharedPreferences("mansai", MODE_PRIVATE).edit()
                            .putString("analysis", "Жду горизонтальный экран Brawl Stars. Джойстик не трогаю.")
                            .apply();
                }
                return;
            }
            // Floating-point mapping covers the complete captured frame. Integer
            // division here used to crop the right/bottom edge on many resolutions.
            float scaleX = width / (float) GRID_W;
            float scaleY = height / (float) GRID_H;
            // Projectile color classes: 1=orange, 2=white, 3=red,
            // 4=purple, 5=blue/cyan, 6=yellow, 7=green.
            // Color is only a first-stage candidate: movement and predicted
            // collision with the player are required before any dodge is sent.
            // Buffers are reused; every scanned cell is overwritten below.

            // Sample four points per grid cell so tiny shots do not disappear
            // between samples when the 2400x1080 screen is reduced to 384x216.
            for (int gy = 8; gy < GRID_H - 18; gy++) {
                float normY = gy / (float) GRID_H;
                if (normY < 0.12f || normY > 0.88f) continue;
                int yBase = Math.min(height - 1, (int) (gy * scaleY));
                int yEnd = Math.max(yBase, Math.min(height - 1,
                        (int) ((gy + 1) * scaleY) - 1));
                int oy1 = yBase + (yEnd - yBase) / 4;
                int oy2 = yBase + ((yEnd - yBase) * 3) / 4;
                for (int gx = 4; gx < GRID_W - 4; gx++) {
                    float normX = gx / (float) GRID_W;
                    if (normX < 0.10f || normX > 0.90f) continue;
                    int xBase = Math.min(width - 1, (int) (gx * scaleX));
                    int xEnd = Math.max(xBase, Math.min(width - 1,
                            (int) ((gx + 1) * scaleX) - 1));
                    int ox1 = xBase + (xEnd - xBase) / 4;
                    int ox2 = xBase + ((xEnd - xBase) * 3) / 4;
                    int orangeVotes = 0, whiteVotes = 0, redVotes = 0;
                    int purpleVotes = 0, blueVotes = 0, yellowVotes = 0, greenVotes = 0;
                    for (int sample = 0; sample < 4; sample++) {
                        int px = xBase + ((sample & 1) == 0 ? ox1 : ox2);
                        int py = yBase + ((sample & 2) == 0 ? oy1 : oy2);
                        int index = py * rowStride + px * pixelStride;
                        if (index + 2 >= buffer.limit()) continue;
                        int r = buffer.get(index) & 255;
                        int g = buffer.get(index + 1) & 255;
                        int b = buffer.get(index + 2) & 255;
                        int max = Math.max(r, Math.max(g, b));
                        int min = Math.min(r, Math.min(g, b));
                        int saturation = max - min;

                        boolean orange = r > 145 && g > 70
                                && r > g * 1.04f && g > b * 1.12f && r - b > 55;
                        boolean white = min > 165 && max > 195 && saturation < 90;
                        boolean red = r > 155 && r > g * 1.28f && r > b * 1.18f;
                        boolean purple = r > 115 && b > 135 && g < Math.min(r, b) * 0.88f;
                        boolean blue = b > 145 && b > r * 1.18f && b > g * 1.08f;
                        boolean yellow = r > 175 && g > 145 && b < 115
                                && r < g * 1.30f && g > b * 1.35f;
                        // Name-tag green can be softened by video compression,
                        // scaling and capture color conversion. Use a wider but
                        // still hue-specific range instead of requiring neon pixels.
                        boolean green = g > 125 && g > r * 1.18f
                                && g > b * 1.12f && g - r > 28;
                        if (orange) orangeVotes++;
                        else if (white) whiteVotes++;
                        else if (red) redVotes++;
                        else if (purple) purpleVotes++;
                        else if (blue) blueVotes++;
                        else if (yellow) yellowVotes++;
                        else if (green) greenVotes++;

                        if (g > 165 && g > r * 1.42f + 18f
                                && g > b * 1.32f + 18f) {
                            greenVotes++;
                        }
                    }

                    // Keep color classes separate so unlike effects cannot merge.
                    if (orangeVotes > 0) colorMask[gy][gx] = 1;
                    else if (whiteVotes > 0) colorMask[gy][gx] = 2;
                    else if (redVotes > 0) colorMask[gy][gx] = 3;
                    else if (purpleVotes > 0) colorMask[gy][gx] = 4;
                    else if (blueVotes > 0) colorMask[gy][gx] = 5;
                    else if (yellowVotes > 0) colorMask[gy][gx] = 6;
                    else if (greenVotes > 0) colorMask[gy][gx] = 7;
                    else colorMask[gy][gx] = 0;
                    greenMask[gy][gx] = greenVotes > 0;
                }
            }

            List<Blob> blobs = findBlobs(colorMask, scaleX, scaleY);
            float[] detectedPlayer = findPlayerAnchor(greenMask, scaleX, scaleY, width, height);
            if (detectedPlayer != null) {
                // Measure player movement from the raw name-tag anchor. This lets
                // the predictor account for strafing instead of treating Colt as stationary.
                if (hasPlayerMotionSample && now - lastPlayerMotionSample <= 450) {
                    float motionDt = Math.max(0.055f,
                            Math.min(0.35f, (now - lastPlayerMotionSample) / 1000f));
                    float rawVx = (detectedPlayer[0] - lastDetectedPlayerX) / motionDt;
                    float rawVy = (detectedPlayer[1] - lastDetectedPlayerY) / motionDt;
                    float rawSpeed = (float) Math.hypot(rawVx, rawVy);
                    float maxPlayerSpeed = Math.min(width, height) * 1.8f;
                    if (rawSpeed > maxPlayerSpeed) {
                        rawVx *= maxPlayerSpeed / rawSpeed;
                        rawVy *= maxPlayerSpeed / rawSpeed;
                    }
                    trackedPlayerVx = trackedPlayerVx * 0.55f + rawVx * 0.45f;
                    trackedPlayerVy = trackedPlayerVy * 0.55f + rawVy * 0.45f;
                    if (Math.hypot(trackedPlayerVx, trackedPlayerVy)
                            < Math.min(width, height) * 0.025f) {
                        trackedPlayerVx *= 0.55f;
                        trackedPlayerVy *= 0.55f;
                    }
                } else {
                    trackedPlayerVx = trackedPlayerVy = 0;
                }
                lastDetectedPlayerX = detectedPlayer[0];
                lastDetectedPlayerY = detectedPlayer[1];
                lastPlayerMotionSample = now;
                hasPlayerMotionSample = true;
                if (!hasPlayerAnchor || now - playerAnchorLastSeen > 1500) {
                    trackedPlayerX = detectedPlayer[0];
                    trackedPlayerY = detectedPlayer[1];
                } else {
                    trackedPlayerX = trackedPlayerX * 0.65f + detectedPlayer[0] * 0.35f;
                    trackedPlayerY = trackedPlayerY * 0.65f + detectedPlayer[1] * 0.35f;
                }
                hasPlayerAnchor = true;
                playerAnchorLastSeen = now;
            } else if (hasPlayerMotionSample) {
                long motionAge = now - lastPlayerMotionSample;
                if (motionAge > 450) trackedPlayerVx = trackedPlayerVy = 0;
                else {
                    trackedPlayerVx *= 0.82f;
                    trackedPlayerVy *= 0.82f;
                }
            }
            // A stale player anchor is unsafe: after half a second without the
            // green tag, automatic movement is disabled until Colt is reacquired.
            boolean playerLocated = hasPlayerAnchor && now - playerAnchorLastSeen <= 550;
            if (!playerLocated) {
                trackedPlayerVx = trackedPlayerVy = 0;
                hasPlayerMotionSample = false;
                sameThreatFrames = 0;
                missedThreatFrames = 0;
                threatColorClass = 0;
                previousBlobs = blobs;
                getSharedPreferences("mansai", MODE_PRIVATE).edit()
                        .putString("analysis", "Не вижу зелёный ник игрока. Джойстик не трогаю.")
                        .apply();
                return;
            }
            float playerX = trackedPlayerX, playerY = trackedPlayerY;
            float minDimension = Math.min(width, height);
            // Ignore animated arena decorations and interface elements far from
            // the player. Only track shots in the player's active danger zone.
            float trackingRadius = minDimension * 0.52f;
            float selfEffectRadius = minDimension * 0.035f;
            List<Blob> nearbyBlobs = new ArrayList<>();
            int orangeObjects = 0, whiteObjects = 0, otherColorObjects = 0;
            for (Blob blob : blobs) {
                float distanceToPlayer = (float) Math.hypot(
                        blob.x - playerX, blob.y - playerY);
                if (distanceToPlayer < selfEffectRadius
                        || distanceToPlayer > trackingRadius) continue;
                nearbyBlobs.add(blob);
                if (blob.colorClass == 1) orangeObjects++;
                else if (blob.colorClass == 2) whiteObjects++;
                else otherColorObjects++;
            }
            blobs = nearbyBlobs;
            boolean[] used = new boolean[previousBlobs.size()];
            boolean foundThreat = false;
            int movingCandidates = 0;
            int towardPlayerCandidates = 0;
            int collisionCandidates = 0;
            // Scale the matching window with elapsed time, but keep a hard cap
            // so nearby unrelated effects cannot be paired as the same shot.
            // Fast robot shots can move a long way between two captured frames.
            // Widen the association window while retaining trajectory confirmation.
            float maxMatchDistance = Math.min(minDimension * 0.26f,
                    Math.max(minDimension * 0.055f, dt * minDimension * 2.15f));
            float bestT = Float.MAX_VALUE, bestX = 0, bestY = 0, bestVx = 0, bestVy = 0;
            int bestColorClass = 0;
            boolean bestIsContinuation = false;
            float collisionRadius = Math.min(width, height) * 0.070f;

            for (Blob blob : blobs) {
                // Track every supported projectile color. Non-orange colors use
                // stricter checks because flashes and arena effects can share them.
                if (blob.colorClass < 1 || blob.colorClass > 7) continue;
                int match = -1;
                float minDistance = Float.MAX_VALUE;
                for (int i = 0; i < previousBlobs.size(); i++) {
                    if (used[i]) continue;
                    Blob prev = previousBlobs.get(i);
                    if (prev.colorClass != blob.colorClass) continue;
                    float dist = (float) Math.hypot(blob.x - prev.x, blob.y - prev.y);
                    float areaPenalty = Math.abs(blob.area - prev.area) * 1.8f;
                    float score = dist + areaPenalty;
                    // Match compact objects with similar size; reject unrelated effects.
                    if (dist >= 1.0f && dist < maxMatchDistance
                            && score < minDistance) {
                        minDistance = score; match = i;
                    }
                }
                if (match < 0) continue;
                Blob prev = previousBlobs.get(match);
                float vx = (blob.x - prev.x) / dt;
                float vy = (blob.y - prev.y) / dt;
                float speed = (float) Math.hypot(vx, vy);
                if (speed < 35f || speed > minDimension * 2.6f) continue;
                // Reject elongated UI elements, health bars and large effects.
                // A compact projectile should have a reasonably balanced bounding box.
                float shapeRatio = Math.max(blob.boxW, blob.boxH)
                        / (float) Math.max(1, Math.min(blob.boxW, blob.boxH));
                float maxShapeRatio = blob.colorClass == 1 ? 4.5f : 3.2f;
                if (shapeRatio > maxShapeRatio) continue;
                used[match] = true;
                // The distance limit was already enforced while matching. Do not
                // apply a second, smaller fixed limit here: it made valid tracks
                // mathematically impossible at the actual capture interval.
                movingCandidates++;

                // Relative velocity is projectile velocity minus Colt's velocity.
                // A bullet that misses a stationary point may still hit a strafing player,
                // and a bullet aimed at the old position may pass behind a moving Colt.
                float relativeVx = vx - trackedPlayerVx;
                float relativeVy = vy - trackedPlayerVy;
                float rx = playerX - blob.x, ry = playerY - blob.y;
                float speed2 = relativeVx * relativeVx + relativeVy * relativeVy;
                if (speed2 < MIN_SPEED * MIN_SPEED) continue;
                float dot = rx * relativeVx + ry * relativeVy;
                if (dot <= 0) continue;
                towardPlayerCandidates++;
                float t = dot / speed2;
                if (t < 0.015f || t > 1.35f) continue;
                float missX = rx - relativeVx * t, missY = ry - relativeVy * t;
                float missDistance = (float) Math.hypot(missX, missY);
                float allowedMissDistance = collisionRadius
                        * (blob.colorClass == 1 ? 1.0f : 0.82f);
                if (missDistance > allowedMissDistance) continue;
                // White flashes are more common than white shots, so require
                // a smaller and more compact white object.
                int maxArea = blob.colorClass == 1 ? 40 : 26;
                int maxBox = blob.colorClass == 1 ? 9 : 8;
                if (blob.area > maxArea || blob.area < 1) continue;
                if (blob.boxW > maxBox || blob.boxH > maxBox) continue;
                // Ignore particles inside the player's own aura, but keep the
                // exclusion tighter so nearby incoming shots are not discarded.
                if (Math.hypot(blob.x - playerX, blob.y - playerY)
                        < Math.min(width, height) * 0.025f) continue;
                collisionCandidates++;
                boolean continuesCurrentTrack = false;
                if (sameThreatFrames > 0 && threatColorClass == blob.colorClass) {
                    float predictionDt = dt * (missedThreatFrames + 1);
                    float predictedX = threatX + threatVx * predictionDt;
                    float predictedY = threatY + threatVy * predictionDt;
                    float trajectoryError = (float) Math.hypot(
                            blob.x - predictedX, blob.y - predictedY);
                    float oldSpeed = (float) Math.hypot(threatVx, threatVy);
                    float directionAgreement = oldSpeed > 0
                            ? (threatVx * vx + threatVy * vy) / (oldSpeed * speed) : -1f;
                    float speedRatio = oldSpeed > 0 ? speed / oldSpeed : 0f;
                    float expectedImpact = Math.max(0f, threatTime - predictionDt);
                    float impactError = Math.abs(t - expectedImpact);
                    boolean strictColorTrack = blob.colorClass != 1;
                    float allowedError = minDimension * (strictColorTrack
                            ? (missedThreatFrames > 0 ? 0.045f : 0.038f)
                            : (missedThreatFrames > 0 ? 0.060f : 0.052f));
                    float minDirection = strictColorTrack ? 0.86f : 0.72f;
                    float minSpeedRatio = strictColorTrack ? 0.65f : 0.50f;
                    float maxSpeedRatio = strictColorTrack ? 1.55f : 2.00f;
                    float maxImpactError = strictColorTrack ? 0.18f : 0.28f;
                    continuesCurrentTrack = trajectoryError < allowedError
                            && directionAgreement > minDirection
                            && speedRatio > minSpeedRatio && speedRatio < maxSpeedRatio
                            && impactError < (missedThreatFrames > 0
                                    ? maxImpactError + 0.06f : maxImpactError);
                }

                // Prefer a candidate that continues the already-confirming
                // projectile track over unrelated moving particles or effects.
                if (continuesCurrentTrack) {
                    if (!bestIsContinuation || t < bestT) {
                        bestT = t; bestX = blob.x; bestY = blob.y;
                        bestVx = vx; bestVy = vy;
                        bestColorClass = blob.colorClass;
                        bestIsContinuation = true;
                        foundThreat = true;
                    }
                } else if (!bestIsContinuation && t < bestT) {
                    bestT = t; bestX = blob.x; bestY = blob.y;
                    bestVx = vx; bestVy = vy;
                    bestColorClass = blob.colorClass;
                    foundThreat = true;
                }
            }

            if (foundThreat) {
                // Predict across a dropped frame using the elapsed number of frames,
                // not just one frame. This avoids losing a real projectile after a brief
                // visual obstruction while still rejecting unrelated moving effects.
                float predictionDt = dt * (missedThreatFrames + 1);
                float predictedX = threatX + threatVx * predictionDt;
                float predictedY = threatY + threatVy * predictionDt;
                float trajectoryError = (float) Math.hypot(bestX - predictedX, bestY - predictedY);
                float oldSpeed = (float) Math.hypot(threatVx, threatVy);
                float newSpeed = (float) Math.hypot(bestVx, bestVy);
                float directionAgreement = oldSpeed > 0 && newSpeed > 0
                        ? (threatVx * bestVx + threatVy * bestVy) / (oldSpeed * newSpeed) : -1f;
                float speedRatio = oldSpeed > 0
                        ? newSpeed / oldSpeed : 1f;
                // A real projectile approaching the player should have a reasonably
                // continuous time-to-impact estimate. Reject unrelated moving effects
                // that happen to cross the same screen area for a frame.
                float expectedThreatTime = Math.max(0f, threatTime - predictionDt);
                float impactTimeError = Math.abs(bestT - expectedThreatTime);
                boolean strictColorTrack = bestColorClass != 1;
                float allowedError = Math.min(width, height)
                        * (strictColorTrack ? 0.038f : 0.052f);
                float minDirection = strictColorTrack ? 0.86f : 0.72f;
                float minSpeedRatio = strictColorTrack ? 0.65f : 0.50f;
                float maxSpeedRatio = strictColorTrack ? 1.55f : 2.00f;
                float maxImpactError = strictColorTrack ? 0.18f : 0.28f;
                boolean sameTrack = sameThreatFrames > 0
                        && bestColorClass == threatColorClass
                        && trajectoryError < allowedError
                        && directionAgreement > minDirection
                        && speedRatio > minSpeedRatio && speedRatio < maxSpeedRatio
                        && impactTimeError < (missedThreatFrames > 0
                                ? maxImpactError + 0.06f : maxImpactError);
                // A confirmed dodge belongs to one projectile track only.
                // When a different incoming shot is selected, unlock a new dodge.
                if (sameThreatFrames > 0 && !sameTrack) {
                    dodgeSentForThreat = false;
                    lockedDodgeX = lockedDodgeY = 0;
                    dodgeLockUntil = 0;
                }
                sameThreatFrames = sameTrack ? sameThreatFrames + 1 : 1;
                threatX = bestX; threatY = bestY;
                threatVx = bestVx; threatVy = bestVy; threatTime = bestT;
                threatColorClass = bestColorClass;
            } else {
                // Keep a confirmed track through one dropped frame caused by
                // particles, animation or temporary occlusion. The next detection
                // must still agree with the predicted position and direction.
                missedThreatFrames++;
                if (missedThreatFrames > 1) {
                    sameThreatFrames = 0;
                    threatX = threatY = threatVx = threatVy = threatTime = 0;
                    threatColorClass = 0;
                    lockedDodgeX = lockedDodgeY = 0;
                    dodgeLockUntil = 0;
                    dodgeSentForThreat = false;
                }
            }
            if (foundThreat) missedThreatFrames = 0;
            previousBlobs = blobs;

            // A matched projectile already has a measured velocity from two capture frames.
            // If its projected path crosses the player's danger radius soon, do not
            // wait for another full matching cycle before beginning the dodge.
            boolean earlyDodge = foundThreat && sameThreatFrames >= 2
                    && threatTime <= 1.25f;
            boolean confirmed = foundThreat && sameThreatFrames >= 2;
            float playerMoveSpeed = (float) Math.hypot(trackedPlayerVx, trackedPlayerVy);
            String status = "КОЛЬТ найден; объекты: оранж. " + orangeObjects
                    + ", белые " + whiteObjects + ", другие " + otherColorObjects
                    + "\nДвижутся: " + movingCandidates + "; к игроку: "
                    + towardPlayerCandidates + "; пересекают путь: " + collisionCandidates
                    + "\nСкорость движения игрока: "
                    + String.format(java.util.Locale.US, "%.0f", playerMoveSpeed) + " px/s\n";
            if (confirmed) {
                float speed = (float) Math.hypot(threatVx, threatVy);
                if (speed < MIN_SPEED) {
                    sameThreatFrames = 0;
                    getSharedPreferences("mansai", MODE_PRIVATE).edit()
                            .putString("analysis", "Траектория потеряна. Джойстик не трогаю.").apply();
                    return;
                }
                // Compare both perpendicular escape routes. Prefer the route that
                // leaves more room before reaching the playfield boundary.
                float dodgeX, dodgeY;
                // Keep the chosen escape side briefly so noisy detections do not
                // make the joystick reverse direction from frame to frame.
                if (now < dodgeLockUntil && Math.hypot(lockedDodgeX, lockedDodgeY) > 0.1f) {
                    dodgeX = lockedDodgeX;
                    dodgeY = lockedDodgeY;
                } else {
                    // Escape perpendicular to the incoming path relative to the
                    // player's current strafe, not merely the projectile's screen vector.
                    float relativeThreatVx = threatVx - trackedPlayerVx;
                    float relativeThreatVy = threatVy - trackedPlayerVy;
                    float relativeThreatSpeed = (float) Math.hypot(
                            relativeThreatVx, relativeThreatVy);
                    if (relativeThreatSpeed < MIN_SPEED) relativeThreatSpeed = speed;
                    float perpX = -relativeThreatVy / relativeThreatSpeed;
                    float perpY = relativeThreatVx / relativeThreatSpeed;
                    float sideA = routeClearance(playerX, playerY, perpX, perpY,
                            width, height, buffer, rowStride, pixelStride);
                    float sideB = routeClearance(playerX, playerY, -perpX, -perpY,
                            width, height, buffer, rowStride, pixelStride);
                    float side = sideA >= sideB ? 1f : -1f;
                    dodgeX = perpX * side;
                    dodgeY = perpY * side;
                    lockedDodgeX = dodgeX;
                    lockedDodgeY = dodgeY;
                    dodgeLockUntil = now + 1100;
                }
                status += projectileColorName(threatColorClass) + " "
                        + (earlyDodge ? "подтверждён. Раннее уклонение. "
                        : "движется к игроку. Подтверждение: " + sameThreatFrames
                                + "/2; столкновение через "
                        + String.format(java.util.Locale.US, "%.2f", threatTime) + " с.");
                if (threatTime <= 1.25f && !dodgeSentForThreat && now - lastDodge > 500
                        && getSharedPreferences("mansai", MODE_PRIVATE)
                        .getBoolean("auto_enabled", false)) {
                    boolean sent = MansAccessibilityService.moveJoystick(dodgeX, dodgeY, 300);
                    if (sent) {
                        lastDodge = now;
                        dodgeSentForThreat = true;
                    }
                    status += sent ? "\nКоманда уклонения отправлена."
                            : "\nНет службы управления. Проверь специальные возможности.";
                }
            } else if (foundThreat) {
                status += "Возможная опасная траектория (" + sameThreatFrames
                        + "/2). Проверяю повторное совпадение траектории.";
            } else if (missedThreatFrames == 1 && sameThreatFrames >= 2) {
                status += "Краткий пропуск кадра. Проверяю продолжение прежней траектории.";
            } else {
                status += "Опасный снаряд не подтверждён. Джойстик не трогаю.";
            }
            getSharedPreferences("mansai", MODE_PRIVATE).edit().putString("analysis", status).apply();
        } catch (Exception e) {
            resetTracking();
            getSharedPreferences("mansai", MODE_PRIVATE).edit()
                    .putString("analysis", "Ошибка анализа: " + e.getClass().getSimpleName()).apply();
        } finally {
            if (image != null) image.close();
        }
    }

    private String projectileColorName(int colorClass) {
        switch (colorClass) {
            case 1: return "Оранжевый снаряд";
            case 2: return "Белый снаряд";
            case 3: return "Красный снаряд";
            case 4: return "Фиолетовый снаряд";
            case 5: return "Синий/голубой снаряд";
            case 6: return "Жёлтый снаряд";
            case 7: return "Зелёный объект";
            default: return "Объект";
        }
    }

    private float routeClearance(float x, float y, float dx, float dy,
                                  int width, int height, ByteBuffer buffer,
                                  int rowStride, int pixelStride) {
        // Score the escape path using both screen edges and visible arena walls.
        // In this map pink blocks and blue water are not walkable; checking them
        // prevents the old edge-only rule from steering directly into a wall.
        float limit = Math.min(width, height) * 0.22f;
        float best = limit;
        float sideX = -dy, sideY = dx;
        for (int i = 1; i <= 8; i++) {
            float distance = limit * i / 8f;
            float px = x + dx * distance;
            float py = y + dy * distance;
            float edge = Math.min(Math.min(px, width - px),
                    Math.min(py - height * 0.12f, height * 0.88f - py));
            best = Math.min(best, edge);
            if (edge < Math.min(width, height) * 0.025f) break;

            boolean blocked = false;
            for (int lane = -1; lane <= 1; lane++) {
                float sampleX = px + sideX * lane * 18f;
                float sampleY = py + sideY * lane * 18f;
                int ix = Math.max(0, Math.min(width - 1, Math.round(sampleX)));
                int iy = Math.max(0, Math.min(height - 1, Math.round(sampleY)));
                int index = iy * rowStride + ix * pixelStride;
                if (index + 2 >= buffer.limit()) continue;
                int r = buffer.get(index) & 255;
                int g = buffer.get(index + 1) & 255;
                int b = buffer.get(index + 2) & 255;
                boolean pinkWall = r > 175 && g > 65 && b > 65
                        && r > g * 1.28f && r > b * 1.18f;
                boolean blueWater = b > 120 && b > r * 1.45f && b > g * 1.20f;
                if (pinkWall || blueWater) {
                    blocked = true;
                    break;
                }
            }
            if (blocked) {
                best = Math.min(best, distance * 0.40f);
                break;
            }
        }
        return best;
    }

    private List<Blob> findBlobs(byte[][] mask, float scaleX, float scaleY) {
        List<Blob> result = new ArrayList<>();
        boolean[][] seen = blobSeen;
        for (int row = 0; row < GRID_H; row++) Arrays.fill(seen[row], false);
        int[] qx = blobQueueX, qy = blobQueueY;
        for (int y = 8; y < GRID_H - 18; y++) {
            for (int x = 4; x < GRID_W - 4; x++) {
                if (mask[y][x] == 0 || seen[y][x]) continue;
                byte colorClass = mask[y][x];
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
                        if (nx < 4 || nx >= GRID_W - 4 || ny < 8 || ny >= GRID_H - 18
                                || seen[ny][nx] || mask[ny][nx] != colorClass) continue;
                        seen[ny][nx] = true; qx[tail] = nx; qy[tail++] = ny;
                    }
                }
                int boxW = maxX - minX + 1, boxH = maxY - minY + 1;
                if (area >= 1 && area <= 48 && boxW <= 10 && boxH <= 10) {
                    result.add(new Blob((sumX / (float) area) * scaleX,
                            (sumY / (float) area) * scaleY, area, boxW, boxH, colorClass));
                }
            }
        }
        return result;
    }

    private float[] findPlayerAnchor(boolean[][] greenMask, float scaleX, float scaleY,
                                      int width, int height) {
        // The player's own name is rendered in bright green. Unlike the health bar,
        // the name stays green even when the player's health becomes low.
        int startY = (int) (GRID_H * 0.20f);
        int endY = (int) (GRID_H * 0.78f);
        int startX = (int) (GRID_W * 0.08f);
        int endX = (int) (GRID_W * 0.92f);
        int[] rowMin = new int[GRID_H];
        int[] rowMax = new int[GRID_H];
        int[] rowCount = new int[GRID_H];

        for (int y = startY; y < endY; y++) {
            int minX = GRID_W, maxX = -1, count = 0;
            for (int x = startX; x < endX; x++) {
                if (!greenMask[y][x]) continue;
                count++;
                minX = Math.min(minX, x);
                maxX = Math.max(maxX, x);
            }
            int rowWidth = maxX >= minX ? maxX - minX + 1 : 0;
            // Ignore huge green scenery and isolated interface marks.
            if (count >= 2 && rowWidth >= 6 && rowWidth <= 100) {
                rowMin[y] = minX;
                rowMax[y] = maxX;
                rowCount[y] = count;
            }
        }

        int bestScore = 0;
        float[] best = null;
        int y = startY;
        while (y < endY) {
            while (y < endY && rowCount[y] == 0) y++;
            if (y >= endY) break;

            int top = y, bottom = y;
            int minX = rowMin[y], maxX = rowMax[y];
            int votes = rowCount[y];
            int scan = y + 1, gap = 0;
            while (scan < endY && gap <= 2) {
                if (rowCount[scan] > 0) {
                    minX = Math.min(minX, rowMin[scan]);
                    maxX = Math.max(maxX, rowMax[scan]);
                    votes += rowCount[scan];
                    bottom = scan;
                    gap = 0;
                } else {
                    gap++;
                }
                scan++;
            }

            int boxW = maxX - minX + 1;
            int boxH = bottom - top + 1;
            float ratio = boxW / (float) Math.max(1, boxH);
            float centerX = (minX + maxX) * 0.5f * scaleX;
            float centerY = (top + bottom) * 0.5f * scaleY;
            if (boxW >= 6 && boxW <= 100 && boxH >= 2 && boxH <= 18
                    && ratio >= 1.25f
                    && centerX > width * 0.12f && centerX < width * 0.88f
                    && centerY > height * 0.16f && centerY < height * 0.78f) {
                int score = votes * boxW;
                if (score > bestScore) {
                    bestScore = score;
                    float anchorX = centerX;
                    // The character stands a short distance below the name tag.
                    float anchorY = Math.min(height * 0.85f, bottom * scaleY + height * 0.11f);
                    best = new float[]{anchorX, anchorY};
                }
            }
            y = scan;
        }
        return best;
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
        resetTracking();
        if (displayManager != null && displayListener != null) {
            displayManager.unregisterDisplayListener(displayListener);
            displayListener = null;
        }
        if (display != null) display.release();
        if (reader != null) {
            reader.setOnImageAvailableListener(null, null);
            reader.close();
        }
        if (projection != null) projection.stop();
        if (thread != null) thread.quitSafely();
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
}
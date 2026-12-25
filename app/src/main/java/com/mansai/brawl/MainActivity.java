package com.mansai.brawl;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

public class MainActivity extends Activity {
    private static final int CAPTURE_REQUEST = 41;
    private TextView status, autoStatus;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaProjectionManager projectionManager;
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (status != null) {
                status.setText(getSharedPreferences("mansai", MODE_PRIVATE).getString("analysis", "Ожидание анализа."));
                boolean enabled = getSharedPreferences("mansai", MODE_PRIVATE).getBoolean("auto_enabled", false);
                autoStatus.setText("Автоуклонение: " + (enabled ? "ВКЛЮЧЕНО" : "выключено"));
            }
            handler.postDelayed(this, 700);
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        projectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 28, 24, 20);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setBackgroundColor(0xFF10131B);

        TextView title = new TextView(this);
        title.setText("MANS-AI"); title.setTextColor(0xFFFFFFFF);
        title.setTextSize(32); title.setGravity(Gravity.CENTER);
        root.addView(title, new LinearLayout.LayoutParams(-1, 68));

        TextView subtitle = new TextView(this);
        subtitle.setText("SAFE DODGE LAB  •  EXPERIMENTAL");
        subtitle.setTextColor(0xFF8DA4C8); subtitle.setTextSize(12); subtitle.setGravity(Gravity.CENTER);
        root.addView(subtitle, new LinearLayout.LayoutParams(-1, 36));

        autoStatus = new TextView(this);
        autoStatus.setTextColor(0xFF7CFFB2); autoStatus.setTextSize(16); autoStatus.setGravity(Gravity.CENTER);
        root.addView(autoStatus, new LinearLayout.LayoutParams(-1, 42));

        status = new TextView(this);
        status.setText("Ожидание анализа."); status.setTextColor(0xFFE7ECF5);
        status.setTextSize(15); status.setPadding(16, 18, 16, 18);
        status.setBackgroundColor(0xFF1B2230);
        root.addView(status, new LinearLayout.LayoutParams(-1, 155));

        Button accessibility = new Button(this);
        accessibility.setText("1. ВКЛЮЧИТЬ СЛУЖБУ УПРАВЛЕНИЯ");
        root.addView(accessibility, new LinearLayout.LayoutParams(-1, 58));
        accessibility.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));

        Button start = new Button(this);
        start.setText("2. НАЧАТЬ АНАЛИЗ ЭКРАНА");
        root.addView(start, new LinearLayout.LayoutParams(-1, 58));
        start.setOnClickListener(v -> startActivityForResult(projectionManager.createScreenCaptureIntent(), CAPTURE_REQUEST));

        Button toggle = new Button(this);
        toggle.setText("ВКЛЮЧИТЬ / ВЫКЛЮЧИТЬ АВТОМАНС");
        root.addView(toggle, new LinearLayout.LayoutParams(-1, 58));
        toggle.setOnClickListener(v -> {
            boolean next = !getSharedPreferences("mansai", MODE_PRIVATE).getBoolean("auto_enabled", false);
            getSharedPreferences("mansai", MODE_PRIVATE).edit().putBoolean("auto_enabled", next).apply();
            getSharedPreferences("mansai", MODE_PRIVATE).edit().putString("analysis",
                    next ? "Автоуклонение включено. Идёт экспериментальный анализ." : "Автоуклонение выключено.").apply();
        });

        Button stop = new Button(this);
        stop.setText("ЭКСТРЕННО ОСТАНОВИТЬ ВСЁ");
        root.addView(stop, new LinearLayout.LayoutParams(-1, 58));
        stop.setOnClickListener(v -> {
            getSharedPreferences("mansai", MODE_PRIVATE).edit().putBoolean("auto_enabled", false).apply();
            stopService(new Intent(this, ScreenCaptureService.class));
            status.setText("Остановлено. Автоуклонение выключено.");
        });

        TextView note = new TextView(this);
        note.setText("\nВажно: это ранний эксперимент. Детектор ищет движущиеся красные области, а не понимает игру как человек. Джойстик предполагается внизу слева. Сначала проверь в тренировке. Возможны ложные срабатывания.");
        note.setTextColor(0xFFFFC56B); note.setTextSize(12);
        root.addView(note, new LinearLayout.LayoutParams(-1, -2));
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(root);
        setContentView(scroll);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == CAPTURE_REQUEST && resultCode == RESULT_OK && data != null) {
            Intent service = new Intent(this, ScreenCaptureService.class);
            service.putExtra("resultCode", resultCode); service.putExtra("data", data);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(service); else startService(service);
            status.setText("Анализ запущен. Переключись в игру после начала захвата.");
        } else if (requestCode == CAPTURE_REQUEST) status.setText("Захват экрана не разрешён.");
    }

    @Override protected void onResume() { super.onResume(); handler.removeCallbacks(refresh); handler.post(refresh); }
    @Override protected void onPause() { handler.removeCallbacks(refresh); super.onPause(); }
}
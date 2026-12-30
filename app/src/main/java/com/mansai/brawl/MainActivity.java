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
import android.graphics.Color;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

public class MainActivity extends Activity {
    private static final int CAPTURE_REQUEST = 41;
    private TextView status;
    private TextView autoStatus;
    private Button runButton;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaProjectionManager projectionManager;

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (status != null) {
                status.setText(getSharedPreferences("mansai", MODE_PRIVATE)
                        .getString("analysis", "Ожидание анализа."));
                updateControls();
            }
            handler.postDelayed(this, 700);
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        projectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(12), dp(18), dp(14));
        root.setBackgroundColor(0xFF10131B);

        TextView title = new TextView(this);
        title.setText("MANS-AI  •  COLT");
        title.setTextColor(Color.WHITE);
        title.setTextSize(28);
        title.setGravity(Gravity.CENTER);
        title.setTypeface(null, 1);
        root.addView(title, new LinearLayout.LayoutParams(-1, dp(48)));

        TextView subtitle = new TextView(this);
        subtitle.setText("COLT MAIN  •  SAFE DODGE  •  EXPERIMENTAL");
        subtitle.setTextColor(0xFF8DA4C8);
        subtitle.setTextSize(11);
        subtitle.setGravity(Gravity.CENTER);
        root.addView(subtitle, new LinearLayout.LayoutParams(-1, dp(26)));

        Button accessibility = makeButton("НАСТРОИТЬ ДОСТУП");
        root.addView(accessibility, new LinearLayout.LayoutParams(-1, dp(56)));
        accessibility.setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));

        runButton = makeButton("ЗАПУСТИТЬ MANS-AI");
        LinearLayout.LayoutParams runParams = new LinearLayout.LayoutParams(-1, dp(60));
        runParams.topMargin = dp(8);
        root.addView(runButton, runParams);
        runButton.setOnClickListener(v -> toggleMansAi());

        autoStatus = new TextView(this);
        autoStatus.setTextColor(0xFFFFC56B);
        autoStatus.setTextSize(13);
        autoStatus.setGravity(Gravity.CENTER);
        autoStatus.setTypeface(null, 1);
        root.addView(autoStatus, new LinearLayout.LayoutParams(-1, dp(42)));

        TextView statusTitle = new TextView(this);
        statusTitle.setText("СОСТОЯНИЕ АНАЛИЗА");
        statusTitle.setTextColor(0xFF8DA4C8);
        statusTitle.setTextSize(11);
        statusTitle.setPadding(dp(4), dp(5), dp(4), dp(4));
        root.addView(statusTitle, new LinearLayout.LayoutParams(-1, dp(28)));

        status = new TextView(this);
        status.setText("Ожидание анализа.");
        status.setTextColor(0xFFE7ECF5);
        status.setTextSize(14);
        status.setPadding(dp(14), dp(12), dp(14), dp(12));
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setBackgroundColor(0xFF1B2230);
        root.addView(status, new LinearLayout.LayoutParams(-1, dp(88)));

        TextView note = new TextView(this);
        note.setText("РЕЖИМ КОЛЬТА: отслеживание движения игрока и прогноз пересечения траекторий снарядов. Детектор не умеет надёжно определять команду или бойца по цвету. Важно: Android может отменять уже удерживаемые касания при автоматическом жесте — сначала проверяй в тренировочной комнате.");
        note.setTextColor(0xFFFFC56B);
        note.setTextSize(11);
        note.setPadding(dp(4), dp(10), dp(4), dp(4));
        root.addView(note, new LinearLayout.LayoutParams(-1, -2));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.addView(root);
        setContentView(scroll);
        updateControls();
    }

    private void toggleMansAi() {
        boolean enabled = getSharedPreferences("mansai", MODE_PRIVATE)
                .getBoolean("auto_enabled", false);
        if (enabled) {
            stopMansAi();
            return;
        }
        if (!MansAccessibilityService.isConnected()) {
            status.setText("Нет доступа к управлению. Нажми «НАСТРОИТЬ ДОСТУП», включи MANS-AI и вернись сюда.");
            updateControls();
            return;
        }
        if (projectionManager != null) {
            startActivityForResult(projectionManager.createScreenCaptureIntent(), CAPTURE_REQUEST);
        } else {
            status.setText("На устройстве недоступен захват экрана.");
        }
    }

    private void stopMansAi() {
        getSharedPreferences("mansai", MODE_PRIVATE).edit()
                .putBoolean("auto_enabled", false)
                .putString("analysis", "MANS-AI остановлен. Автоуклонение выключено.")
                .apply();
        stopService(new Intent(this, ScreenCaptureService.class));
        updateControls();
    }

    private Button makeButton(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(13);
        button.setAllCaps(false);
        button.setTextColor(Color.WHITE);
        button.setMinHeight(dp(50));
        button.setPadding(dp(8), 0, dp(8), 0);
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF315C91));
        return button;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void updateControls() {
        if (autoStatus == null || runButton == null) return;
        boolean enabled = getSharedPreferences("mansai", MODE_PRIVATE)
                .getBoolean("auto_enabled", false);
        boolean accessReady = MansAccessibilityService.isConnected();
        autoStatus.setText("АВТОМАНС: " + (enabled ? "ВКЛ" : "ВЫКЛ")
                + "  •  ДОСТУП: " + (accessReady ? "ЕСТЬ" : "НЕТ"));
        autoStatus.setTextColor(accessReady && enabled ? 0xFF75F0A5 : 0xFFFFC56B);
        runButton.setText(enabled ? "ОСТАНОВИТЬ MANS-AI" : "ЗАПУСТИТЬ MANS-AI");
        runButton.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                enabled ? 0xFF8E3038 : 0xFF287A55));
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == CAPTURE_REQUEST && resultCode == RESULT_OK && data != null) {
            if (!MansAccessibilityService.isConnected()) {
                getSharedPreferences("mansai", MODE_PRIVATE).edit()
                        .putBoolean("auto_enabled", false)
                        .putString("analysis", "Служба управления не подключена. Включи доступ и запусти MANS-AI снова.")
                        .apply();
                status.setText("Служба управления отключена. Нажми «НАСТРОИТЬ ДОСТУП» и включи MANS-AI.");
                updateControls();
                return;
            }
            getSharedPreferences("mansai", MODE_PRIVATE).edit()
                    .putBoolean("auto_enabled", true)
                    .putString("analysis", "COLT MODE запущен. Отслеживаю движение игрока и опасные траектории.")
                    .apply();
            Intent service = new Intent(this, ScreenCaptureService.class);
            service.putExtra("resultCode", resultCode);
            service.putExtra("data", data);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(service);
            else startService(service);
            status.setText("Анализ запущен. Переключись в игру после начала захвата.");
        } else if (requestCode == CAPTURE_REQUEST) {
            status.setText("Захват экрана не разрешён. MANS-AI не запущен.");
        }
        updateControls();
    }

    @Override protected void onResume() {
        super.onResume();
        handler.removeCallbacks(refresh);
        handler.post(refresh);
    }

    @Override protected void onPause() {
        handler.removeCallbacks(refresh);
        super.onPause();
    }
}
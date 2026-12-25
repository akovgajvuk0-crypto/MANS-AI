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
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

public class MainActivity extends Activity {
    private static final int CAPTURE_REQUEST = 41;
    private TextView status;
    private TextView autoStatus;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaProjectionManager projectionManager;

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (status != null) {
                status.setText(getSharedPreferences("mansai", MODE_PRIVATE)
                        .getString("analysis", "Ожидание анализа."));
                boolean enabled = getSharedPreferences("mansai", MODE_PRIVATE)
                        .getBoolean("auto_enabled", false);
                autoStatus.setText("АВТОМАНС: " + (enabled ? "ВКЛЮЧЁН" : "ВЫКЛЮЧЕН"));
                autoStatus.setTextColor(enabled ? 0xFF75F0A5 : 0xFFFFC56B);
            }
            handler.postDelayed(this, 700);
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        projectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(10), dp(16), dp(12));
        root.setBackgroundColor(0xFF10131B);

        TextView title = new TextView(this);
        title.setText("MANS-AI");
        title.setTextColor(Color.WHITE);
        title.setTextSize(27);
        title.setGravity(Gravity.CENTER);
        title.setTypeface(null, 1);
        root.addView(title, new LinearLayout.LayoutParams(-1, dp(42)));

        TextView subtitle = new TextView(this);
        subtitle.setText("SAFE DODGE LAB  •  EXPERIMENTAL");
        subtitle.setTextColor(0xFF8DA4C8);
        subtitle.setTextSize(11);
        subtitle.setGravity(Gravity.CENTER);
        root.addView(subtitle, new LinearLayout.LayoutParams(-1, dp(24)));

        // Основные кнопки находятся сразу под заголовком и видны без прокрутки.
        LinearLayout rowOne = new LinearLayout(this);
        rowOne.setOrientation(LinearLayout.HORIZONTAL);
        rowOne.setGravity(Gravity.CENTER);
        root.addView(rowOne, new LinearLayout.LayoutParams(-1, dp(58)));

        Button accessibility = makeButton("1. ДОСТУП");
        rowOne.addView(accessibility, weightedButton());
        accessibility.setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));

        Button start = makeButton("2. ЗАПУСТИТЬ АНАЛИЗ");
        rowOne.addView(start, weightedButton());
        start.setOnClickListener(v -> {
            if (projectionManager != null) {
                startActivityForResult(projectionManager.createScreenCaptureIntent(), CAPTURE_REQUEST);
            } else {
                status.setText("На устройстве недоступен захват экрана.");
            }
        });

        LinearLayout rowTwo = new LinearLayout(this);
        rowTwo.setOrientation(LinearLayout.HORIZONTAL);
        rowTwo.setGravity(Gravity.CENTER);
        root.addView(rowTwo, new LinearLayout.LayoutParams(-1, dp(58)));

        Button toggle = makeButton("3. АВТОМАНС");
        rowTwo.addView(toggle, weightedButton());
        toggle.setOnClickListener(v -> {
            boolean next = !getSharedPreferences("mansai", MODE_PRIVATE)
                    .getBoolean("auto_enabled", false);
            getSharedPreferences("mansai", MODE_PRIVATE).edit()
                    .putBoolean("auto_enabled", next)
                    .putString("analysis", next
                            ? "Автоуклонение включено. Идёт экспериментальный анализ."
                            : "Автоуклонение выключено.")
                    .apply();
            updateAutoLabel();
        });

        Button stop = makeButton("4. СТОП");
        rowTwo.addView(stop, weightedButton());
        stop.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF8E3038));
        stop.setOnClickListener(v -> {
            getSharedPreferences("mansai", MODE_PRIVATE).edit()
                    .putBoolean("auto_enabled", false)
                    .putString("analysis", "Остановлено. Автоуклонение выключено.")
                    .apply();
            stopService(new Intent(this, ScreenCaptureService.class));
            updateAutoLabel();
        });

        autoStatus = new TextView(this);
        autoStatus.setTextColor(0xFFFFC56B);
        autoStatus.setTextSize(13);
        autoStatus.setGravity(Gravity.CENTER);
        autoStatus.setTypeface(null, 1);
        root.addView(autoStatus, new LinearLayout.LayoutParams(-1, dp(32)));

        TextView statusTitle = new TextView(this);
        statusTitle.setText("СОСТОЯНИЕ АНАЛИЗА");
        statusTitle.setTextColor(0xFF8DA4C8);
        statusTitle.setTextSize(11);
        statusTitle.setPadding(dp(4), dp(5), dp(4), dp(4));
        root.addView(statusTitle, new LinearLayout.LayoutParams(-1, dp(27)));

        status = new TextView(this);
        status.setText("Ожидание анализа.");
        status.setTextColor(0xFFE7ECF5);
        status.setTextSize(14);
        status.setPadding(dp(12), dp(10), dp(12), dp(10));
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setBackgroundColor(0xFF1B2230);
        root.addView(status, new LinearLayout.LayoutParams(-1, dp(82)));

        TextView note = new TextView(this);
        note.setText("Важно: ранний экспериментальный детектор. Возможны ложные срабатывания. Сначала проверяй только в тренировочной комнате.");
        note.setTextColor(0xFFFFC56B);
        note.setTextSize(11);
        note.setPadding(dp(4), dp(8), dp(4), dp(4));
        root.addView(note, new LinearLayout.LayoutParams(-1, -2));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.addView(root);
        setContentView(scroll);
        updateAutoLabel();
    }

    private Button makeButton(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(11);
        button.setAllCaps(false);
        button.setTextColor(Color.WHITE);
        button.setMinHeight(dp(48));
        button.setPadding(dp(4), 0, dp(4), 0);
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF315C91));
        return button;
    }

    private LinearLayout.LayoutParams weightedButton() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(52), 1f);
        params.setMargins(dp(3), dp(2), dp(3), dp(2));
        return params;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void updateAutoLabel() {
        if (autoStatus == null) return;
        boolean enabled = getSharedPreferences("mansai", MODE_PRIVATE)
                .getBoolean("auto_enabled", false);
        autoStatus.setText("АВТОМАНС: " + (enabled ? "ВКЛЮЧЁН" : "ВЫКЛЮЧЕН"));
        autoStatus.setTextColor(enabled ? 0xFF75F0A5 : 0xFFFFC56B);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == CAPTURE_REQUEST && resultCode == RESULT_OK && data != null) {
            Intent service = new Intent(this, ScreenCaptureService.class);
            service.putExtra("resultCode", resultCode);
            service.putExtra("data", data);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(service);
            else startService(service);
            status.setText("Анализ запущен. Переключись в игру после начала захвата.");
        } else if (requestCode == CAPTURE_REQUEST) {
            status.setText("Захват экрана не разрешён.");
        }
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
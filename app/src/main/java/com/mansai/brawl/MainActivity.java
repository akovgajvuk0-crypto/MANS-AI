package com.mansai.brawl;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity {
    private static final int CAPTURE_REQUEST = 41;
    private TextView status;
    private MediaProjectionManager projectionManager;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        projectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(28, 48, 28, 28);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setBackgroundColor(0xFF10131B);

        TextView title = new TextView(this);
        title.setText("MANS-AI");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(32);
        title.setGravity(Gravity.CENTER);
        root.addView(title, new LinearLayout.LayoutParams(-1, 90));

        TextView subtitle = new TextView(this);
        subtitle.setText("SAFE DODGE LAB  •  EXPERIMENTAL");
        subtitle.setTextColor(0xFF8DA4C8);
        subtitle.setTextSize(13);
        subtitle.setGravity(Gravity.CENTER);
        root.addView(subtitle, new LinearLayout.LayoutParams(-1, 42));

        status = new TextView(this);
        status.setText("Статус: ожидание\n\nНажми «Начать анализ», затем разреши захват экрана.");
        status.setTextColor(0xFFE7ECF5);
        status.setTextSize(16);
        status.setPadding(18, 24, 18, 24);
        status.setBackgroundColor(0xFF1B2230);
        root.addView(status, new LinearLayout.LayoutParams(-1, 180));

        Button start = new Button(this);
        start.setText("НАЧАТЬ АНАЛИЗ ЭКРАНА");
        root.addView(start, new LinearLayout.LayoutParams(-1, 60));
        start.setOnClickListener(v -> startActivityForResult(projectionManager.createScreenCaptureIntent(), CAPTURE_REQUEST));

        Button stop = new Button(this);
        stop.setText("ОСТАНОВИТЬ АНАЛИЗ");
        root.addView(stop, new LinearLayout.LayoutParams(-1, 60));
        stop.setOnClickListener(v -> {
            stopService(new Intent(this, ScreenCaptureService.class));
            status.setText("Статус: остановлено");
        });

        TextView note = new TextView(this);
        note.setText("\nВажно: это ранний эксперимент. Красные/оранжевые участки не всегда являются атаками. Автоматическое управление персонажем пока отключено.");
        note.setTextColor(0xFFFFC56B);
        note.setTextSize(13);
        root.addView(note, new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(root);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == CAPTURE_REQUEST && resultCode == RESULT_OK && data != null) {
            Intent service = new Intent(this, ScreenCaptureService.class);
            service.putExtra("resultCode", resultCode);
            service.putExtra("data", data);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(service); else startService(service);
            status.setText("Статус: анализ запущен\nОткрой игру или тренировочную запись. Результат появится здесь после обновления приложения.");
        } else if (requestCode == CAPTURE_REQUEST) {
            status.setText("Захват экрана не разрешён.");
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (status != null) {
            String result = getSharedPreferences("mansai", MODE_PRIVATE).getString("analysis", null);
            if (result != null) status.setText("Последний анализ:\n" + result);
        }
    }
}

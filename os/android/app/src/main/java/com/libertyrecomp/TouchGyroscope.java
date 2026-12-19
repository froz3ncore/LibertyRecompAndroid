package com.libertyrecomp;

import android.app.Activity;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.view.Display;

import java.util.List;

/** Registered only while a context-layout game has foreground focus. */
final class TouchGyroscope implements SensorEventListener {
    private final Activity activity;
    private final SensorManager manager;
    private final Sensor sensor;
    private final boolean aimOnly;
    private final float gain;
    private boolean registered;

    private static native void nativeSample(float x, float y, int rotation, long timestamp,
                                            float gain, boolean aimOnly);

    static TouchGyroscope fromArguments(Activity activity, List<String> args) {
        final String modeKey = "--android_touch_gyro=";
        final String gainKey = "--android_touch_gyro_pct=";
        String mode = "off";
        int percent = 100;
        for (String arg : args) {
            if (arg.startsWith(modeKey)) mode = arg.substring(modeKey.length());
            if (arg.startsWith(gainKey)) {
                try {
                    percent = Integer.parseInt(arg.substring(gainKey.length()));
                } catch (NumberFormatException ignored) {
                    percent = 100;
                }
            }
        }
        args.removeIf(arg -> arg.startsWith(modeKey) || arg.startsWith(gainKey));
        if (!args.contains("--gta4_touch_layout=context") || args.contains("--touch_controls=off")
                || !("aim".equals(mode) || "always".equals(mode))) return null;
        return new TouchGyroscope(activity, "aim".equals(mode), Math.max(10, Math.min(300, percent)));
    }

    private TouchGyroscope(Activity activity, boolean aimOnly, int percent) {
        this.activity = activity;
        this.aimOnly = aimOnly;
        gain = percent / 100f;
        manager = activity.getSystemService(SensorManager.class);
        sensor = manager == null ? null : manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
    }

    void setActive(boolean active) {
        if (registered == active || sensor == null) return;
        if (active) {
            registered = manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME);
        } else {
            registered = false;
            manager.unregisterListener(this);
            nativeSample(0, 0, 0, 0, gain, aimOnly);
        }
    }

    @Override public void onSensorChanged(SensorEvent event) {
        if (!registered) return;
        Display display = activity.getWindow().getDecorView().getDisplay();
        if (display != null) nativeSample(event.values[0], event.values[1],
                display.getRotation(), event.timestamp, gain, aimOnly);
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
}

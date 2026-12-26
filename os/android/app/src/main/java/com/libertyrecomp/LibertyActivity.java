package com.libertyrecomp;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.res.AssetManager;
import android.graphics.Typeface;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.libsdl.app.SDLActivity;
import org.libsdl.app.SDLSurface;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Hosts the Graine RexGlue runtime.
 *
 * <p>SDL owns the window, the event loop and the native thread. Before SDL
 * loads libmain.so this class only prepares what the runtime reads from the
 * environment:</p>
 * <ul>
 *   <li>{@code XDG_DATA_HOME} - the app's external files directory. The title
 *       keeps everything under {@code LibertyRecomp/} there, so the game is
 *       pushed to {@code /sdcard/Android/data/com.libertyrecomp/files/LibertyRecomp/game}
 *       without any storage permission.</li>
 *   <li>{@code REX_RESOURCES_DIR} - fonts, button prompts and the RPF key,
 *       copied out of the APK on the first launch of each install.</li>
 *   <li>{@code args.txt} next to {@code LibertyRecomp/} - one cvar per line,
 *       passed to SDL_main, so settings change without a rebuild.</li>
 *   <li>{@code driver.txt} beside it - "system" to bypass the bundled Turnip
 *       Vulkan driver.</li>
 * </ul>
 */
public class LibertyActivity extends SDLActivity {

    private static final String TAG = "LibertyRecomp";
    private static final String RESOURCES = "Resources";
    private static final String RESOURCES_STAMP = ".stamp";
    private static final String DEFAULT_ARGS = "default_args.txt";

    private String[] mArguments = new String[0];
    private boolean mChineseTouchLabels;
    private TouchGyroscope mTouchGyro;
    private TouchSessionPanel mTouchPanel;
    private boolean mEnableTouchPanel;
    private boolean mTouchResumed;
    /** "--android_surface=WxH" in args.txt: fixed swapchain size, scaled to the panel by the display hardware. */
    private static final String SURFACE_ARGUMENT = "--android_surface=";
    private int mSurfaceWidth;
    private int mSurfaceHeight;
    private String mDriverMode = DriverBridge.TURNIP;
    /** driver.txt as found, for the launch report. */
    private String mDriverText;
    private File mDataRoot;
    static final String EXTRA_SYSTEM_DRIVER_RETRY = "system_driver_retry";
    private GpuWatchdog mGpuWatchdog;
    private static final String LAUNCH_REPORT = "last_launch.txt";
    /** Intent extra from the launcher's "Play (Debug Log)". */
    static final String EXTRA_DEBUG_LOG = "debug_log";
    static final String EXTRA_ZH_MENU = "zh_menu_preview";
    /** Full Chinese pack (opt-in, off by default); USA RPF/XEX stay intact. */
    static final String EXTRA_ZH_FULL = "zh_full";
    static final String EXTRA_TRAINER = "single_player_trainer";
    static final String EXTRA_QUICK_RESUME = "quick_resume";
    static final String EXTRA_START_EPISODE = "start_episode";
    private String mStartEpisode;

    static boolean isDirectEpisode(String episode) {
        return "tlad".equals(episode) || "tbogt".equals(episode);
    }
    private static native void nativeQuickResumeBackground(boolean background);
    private boolean mQuickResume;
    static native int nativeTrainerSubmit(int action, int arg0, int arg1);
    static native int nativeTrainerStatus();
    static native int[] nativeTrainerState();
    static native void nativeTrainerSetMenuOpen(boolean open);
    private TrainerOverlay mTrainer;
    static final String LAUNCHER_SETTINGS_MARKER = "# LibertyRecomp launcher graphics settings";
    /** Launcher "Performance test settings": no sun shadow map. */
    static final String EXTRA_SHADOWS_OFF = "perf_shadows_off";
    /** Launcher "Performance test settings": fixed 0.5 draw distance. */
    static final String EXTRA_HALF_DRAW_DISTANCE = "perf_half_draw_distance";
    /** Launcher "Performance test settings": GPU held at its highest clock. */
    static final String EXTRA_GPU_TURBO = "perf_gpu_turbo";
    /** Launcher "Performance test settings": Android's sustained performance mode. */
    static final String EXTRA_SUSTAINED = "perf_sustained";
    /** Launcher "Performance test settings": draw distance follows thermal headroom. */
    static final String EXTRA_THERMAL_GUARD = "perf_thermal_guard";
    /** Launcher "Performance test settings": the port's shortcuts off (gta4_hack_registry.h). */
    static final String EXTRA_SAFE_MODE = "perf_safe_mode";
    /** Launcher "Performance test settings": reflection intervals in frames. */
    static final String EXTRA_WATER_REFLECTION_INTERVAL = "perf_water_reflection_interval";
    static final String EXTRA_OTHER_REFLECTION_INTERVAL = "perf_other_reflection_interval";
    private static final int REQUEST_LIBERTY_TOUCH_EDITOR = 742;
    private boolean mDebugLog;
    private File mDebugLogFile;
    private boolean mLibertyTouchLayout;
    private boolean mTouchEditorOpen;
    private Handler mTouchEditorPollHandler;
    private final Runnable mTouchEditorPollTick = new Runnable() {
        @Override
        public void run() {
            if (mLibertyTouchLayout && mTouchResumed && !mTouchEditorOpen) {
                try {
                    int ctx = nativePollTouchEditorRequest();
                    if (ctx >= 0) {
                        mTouchEditorOpen = true;
                        Intent ed = new Intent(LibertyActivity.this, TouchEditorActivity.class);
                        ed.putExtra(TouchEditorActivity.EXTRA_CONTEXT, ctx);
                        startActivityForResult(ed, REQUEST_LIBERTY_TOUCH_EDITOR);
                        return;
                    }
                } catch (UnsatisfiedLinkError ignored) {
                    mLibertyTouchLayout = false;
                    return;
                }
            }
            if (mTouchEditorPollHandler != null && mLibertyTouchLayout && mTouchResumed) {
                mTouchEditorPollHandler.postDelayed(this, 300);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        prepareEnvironment();
        super.onCreate(savedInstanceState);
        mQuickResume = getIntent() != null && getIntent().getBooleanExtra(EXTRA_QUICK_RESUME, false);
        // A controller-driven game sends no touch events for minutes at a time.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // Steady clocks the device can hold, instead of peaks followed by
        // throttling (only where the device supports it).
        Intent intent = getIntent();
        if (intent != null && intent.getBooleanExtra(EXTRA_SUSTAINED, false)) {
            android.os.PowerManager power = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            boolean supported = power != null && power.isSustainedPerformanceModeSupported();
            if (supported) getWindow().setSustainedPerformanceMode(true);
            android.util.Log.w("LibertyRecomp", "sustained performance mode: "
                    + (supported ? "on" : "not supported by this device"));
        }
        setupOsd();
        if (mEnableTouchPanel) mTouchPanel = new TouchSessionPanel(this, mChineseTouchLabels);
        if (intent != null && intent.getBooleanExtra(EXTRA_TRAINER, false)) {
            mTrainer = new TrainerOverlay(this);
            addContentView(mTrainer, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        }
    }

    private void updateQuickResume(boolean background) {
        if (!mQuickResume) return;
        try {
            nativeQuickResumeBackground(background);
        } catch (UnsatisfiedLinkError unavailable) {
            mQuickResume = false;
            android.util.Log.w("QuickResume", "Native library unavailable", unavailable);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        updateQuickResume(false);
    }

    @Override
    protected void onStop() {
        // Notification shade and transient focus changes should not suspend play.
        updateQuickResume(!isFinishing() && !isChangingConfigurations());
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mGpuWatchdog != null) mGpuWatchdog.setForeground(hasWindowFocus());
        mTouchResumed = true;
        if (mTouchPanel != null) mTouchPanel.setRunning(true);
        if (mTouchGyro != null) mTouchGyro.setActive(hasWindowFocus());
        if (mLibertyTouchLayout) {
            if (mTouchEditorPollHandler == null) mTouchEditorPollHandler = new Handler(Looper.getMainLooper());
            mTouchEditorPollHandler.removeCallbacks(mTouchEditorPollTick);
            mTouchEditorPollHandler.postDelayed(mTouchEditorPollTick, 300);
        }
    }

    @Override
    protected void onPause() {
        if (mGpuWatchdog != null) mGpuWatchdog.setForeground(false);
        mTouchResumed = false;
        if (mTouchEditorPollHandler != null) mTouchEditorPollHandler.removeCallbacks(mTouchEditorPollTick);
        if (mTouchPanel != null) mTouchPanel.setRunning(false);
        if (mTouchGyro != null) mTouchGyro.setActive(false);
        cancelPhoneVibration();
        if (mTrainer != null) mTrainer.close();
        super.onPause();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQUEST_LIBERTY_TOUCH_EDITOR) {
            mTouchEditorOpen = false;
            if (resultCode == RESULT_OK) {
                try {
                    nativeReloadLibertyTouchLayout();
                } catch (UnsatisfiedLinkError ignored) {
                }
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    protected void onDestroy() {
        if (mGpuWatchdog != null) mGpuWatchdog.stop();
        if (mTouchEditorPollHandler != null) mTouchEditorPollHandler.removeCallbacks(mTouchEditorPollTick);
        if (mTouchPanel != null) mTouchPanel.setRunning(false);
        if (mTouchGyro != null) mTouchGyro.setActive(false);
        updateQuickResume(false);
        cancelPhoneVibration();
        try {
            nativeClearPhoneVibration();
        } catch (UnsatisfiedLinkError ignored) {
        }
        if (mTrainer != null) mTrainer.destroy();
        super.onDestroy();
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        if (mTrainer != null && mTrainer.isMenuOpen()) {
            int code = event.getKeyCode();
            if (code == android.view.KeyEvent.KEYCODE_BACK
                    || code == android.view.KeyEvent.KEYCODE_ESCAPE
                    || code == android.view.KeyEvent.KEYCODE_BUTTON_B) {
                if (event.getAction() == android.view.KeyEvent.ACTION_UP) {
                    mTrainer.close();
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onBackPressed() {
        if (!mDebugLog || mGpuWatchdog == null || isFinishing()) {
            super.onBackPressed();
            return;
        }
        boolean zh = Locale.getDefault().getLanguage().equals("zh");
        new AlertDialog.Builder(this)
                .setTitle(zh ? "保存现场并返回启动器？" : "Save diagnostics and return to the launcher?")
                .setMessage(zh ? "游戏进程将结束，未保存的进度会丢失。"
                        : "The game process will end. Unsaved progress will be lost.")
                .setPositiveButton(zh ? "保存现场并退出" : "Save diagnostics and exit",
                        (dialog, which) -> mGpuWatchdog.returnWithPlayerSnapshot())
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // ---------------------------------------------------------------------
    // Debug OSD: FPS, frame time, CPU, memory, power.
    //
    // FPS and frame time come from the engine's perf counter registry through
    // nativeGetPerf() (android_perf_jni.cpp); they read zero unless the game gets
    // --diagnostics=true --diagnostics_categories=native-profiler.
    //
    // Everything else is read here rather than in native code, because Android
    // denies /sys/class/power_supply and /sys/class/kgsl to app processes, so
    // sysfs is not an option and BatteryManager is the only way to the current
    // draw. GPU utilisation has no unprivileged source at all; frame time and
    // draw calls stand in for it.
    //
    // Disable with "--osd=false" in args.txt.
    // ---------------------------------------------------------------------
    private static native float[] nativeGetPerf();
    private static native int nativePollTouchEditorRequest();
    private static native void nativeReloadLibertyTouchLayout();
    private native void nativeInitPhoneVibration();
    private native void nativeClearPhoneVibration();
    private Vibrator mPhoneVibrator;

    private Vibrator ensurePhoneVibrator() {
        if (mPhoneVibrator != null) return mPhoneVibrator;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                VibratorManager manager = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                if (manager != null) mPhoneVibrator = manager.getDefaultVibrator();
            }
            if (mPhoneVibrator == null) {
                mPhoneVibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            }
        } catch (Throwable ignored) {
        }
        return mPhoneVibrator;
    }

    @SuppressWarnings("unused") // Called via JNI from InputSystem::SetState when android_phone_vibration=true.
    public void setPhoneVibration(int leftMotor, int rightMotor) {
        Vibrator vibrator = ensurePhoneVibrator();
        if (vibrator == null || !vibrator.hasVibrator()) return;
        int peak = Math.max(Math.max(0, leftMotor), Math.max(0, rightMotor));
        try {
            if (peak <= 0) {
                vibrator.cancel();
                return;
            }
            int amplitude = vibrator.hasAmplitudeControl()
                    ? Math.max(1, Math.min(255, (peak * 255 + 32767) / 65535))
                    : VibrationEffect.DEFAULT_AMPLITUDE;
            vibrator.vibrate(VibrationEffect.createOneShot(180, amplitude));
        } catch (Throwable ignored) {
        }
    }

    private void cancelPhoneVibration() {
        if (mPhoneVibrator == null) return;
        try {
            mPhoneVibrator.cancel();
        } catch (Throwable ignored) {
        }
    }

    private TextView mOsd;
    private Handler mOsdHandler;
    private long mOsdLastTicks = -1L;
    private long mOsdLastAt = 0L;
    /** Set once nativeGetPerf() proves unavailable, so it is not called every second. */
    private boolean mOsdPerfUnavailable;
    private boolean mOsdEnabled = true;
    private boolean mOsdShowFps = true;
    private boolean mOsdShowCpu = true;
    private boolean mOsdShowRam = true;
    private boolean mOsdShowPower = true;
    private boolean mOsdShowBattery = true;
    private boolean mOsdShowAudio = true;
    private boolean mOsdShowRootGpu = false;
    private boolean mRootGpuUnavailable = false;
    private volatile String mRootGpuText = "";
    private volatile boolean mRootGpuPending = false;

    private final Runnable mOsdTick = new Runnable() {
        @Override
        public void run() {
            try {
                updateOsd();
            } catch (Throwable t) {
                Log.w(TAG, "OSD update failed", t);
            }
            if (mOsdHandler != null) mOsdHandler.postDelayed(this, 1000);
        }
    };

    private void setupOsd() {
        if (!mOsdEnabled) return;
        if (!mOsdShowFps && !mOsdShowCpu && !mOsdShowRam
                && !mOsdShowPower && !mOsdShowBattery && !mOsdShowAudio && !mOsdShowRootGpu) {
            return;
        }
        try {
            mOsd = new TextView(this);
            mOsd.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            mOsd.setTypeface(Typeface.MONOSPACE);
            mOsd.setTextColor(0xFFD8E2F0);
            mOsd.setBackgroundColor(0x88000000);
            mOsd.setPadding(14, 5, 14, 5);
            mOsd.setClickable(false);
            mOsd.setFocusable(false);
            mOsd.setSingleLine(true);
            mOsd.setGravity(Gravity.CENTER);
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            params.topMargin = 10;
            addContentView(mOsd, params);
        } catch (Throwable t) {
            Log.w(TAG, "OSD view could not be added", t);
            mOsd = null;
            return;
        }
        mOsdHandler = new Handler(Looper.getMainLooper());
        mOsdHandler.postDelayed(mOsdTick, 600);
    }

    private void updateOsd() {
        if (mOsd == null) return;

        float fps = 0f, frameMs = 0f, draws = 0f, queue = 0f, latencyMs = 0f;
        if ((mOsdShowFps || mOsdShowAudio) && !mOsdPerfUnavailable) {
            try {
                float[] perf = nativeGetPerf();
                if (perf != null && perf.length >= 5) {
                    fps = perf[0];
                    frameMs = perf[1];
                    draws = perf[2];
                    queue = perf[3];
                    latencyMs = perf[4];
                }
            } catch (Throwable t) {
                // Library not loaded yet, or the symbol is missing.
                mOsdPerfUnavailable = true;
            }
        }

        List<String> parts = new ArrayList<>(6);
        if (mOsdShowFps) {
            float displayFps = frameMs > 0f ? (1000.0f / frameMs) : fps;
            if (displayFps > 0f) {
                parts.add(String.format(Locale.US, "FPS %4.1f %5.1fms %4dd",
                        Math.min(displayFps, 99.9f),
                        Math.min(frameMs, 999.9f),
                        Math.min(Math.max((int) draws, 0), 9999)));
            } else {
                parts.add("FPS  n/a  --.-ms    0d");
            }
        }

        if (mOsdShowRootGpu && !mRootGpuUnavailable) {
            triggerRootGpuSample();
            String gpu = mRootGpuText;
            if (gpu != null && !gpu.isEmpty()) parts.add(gpu);
        }

        if (mOsdShowCpu) {
            long now = SystemClock.elapsedRealtime();
            long ticks = readSelfCpuTicks();
            String cpuText = "CPU ---%";
            if (ticks >= 0) {
                if (mOsdLastTicks >= 0 && now > mOsdLastAt) {
                    double percent = (ticks - mOsdLastTicks) * 1000.0 / (now - mOsdLastAt);
                    cpuText = String.format(Locale.US, "CPU %3.0f%%", Math.min(percent, 999.0));
                }
                mOsdLastTicks = ticks;
                mOsdLastAt = now;
            }
            parts.add(cpuText);
        }

        if (mOsdShowRam) {
            long rssKb = readSelfRssKb();
            parts.add(rssKb > 0
                    ? String.format(Locale.US, "%4.0fMB", Math.min(rssKb / 1024.0, 9999.0))
                    : "  --MB");
        }

        if (mOsdShowPower || mOsdShowBattery) {
            String pwr = readPowerLine(mOsdShowPower, mOsdShowBattery);
            if (!pwr.isEmpty()) parts.add(pwr);
        }

        if (mOsdShowAudio) {
            parts.add(String.format(Locale.US, "Aq%3.0f %3.0fms",
                    Math.min(Math.max(queue, 0f), 999f),
                    Math.min(Math.max(latencyMs, 0f), 999f)));
        }

        if (parts.isEmpty()) {
            mOsd.setVisibility(View.GONE);
            return;
        }
        mOsd.setVisibility(View.VISIBLE);
        StringBuilder sb = new StringBuilder(160);
        for (int i = 0; i < parts.size(); ++i) {
            if (i > 0) sb.append(" | ");
            sb.append(parts.get(i));
        }
        mOsd.setText(sb.toString());
    }

    /** Optional Root-only GPU telemetry interface; disables itself cleanly on non-root devices. */
    private void triggerRootGpuSample() {
        if (mRootGpuPending || mRootGpuUnavailable) return;
        mRootGpuPending = true;
        new Thread(() -> {
            try {
                File directBusy = new File("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage");
                if (directBusy.canRead()) {
                    String val = readFirstLine(directBusy);
                    if (val != null && !val.isEmpty()) {
                        mRootGpuText = "GPU " + val.trim();
                        return;
                    }
                }
                Process proc = new ProcessBuilder("su", "-c",
                        "cat /sys/class/kgsl/kgsl-3d0/gpu_busy_percentage 2>/dev/null")
                        .redirectErrorStream(true).start();
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line = reader.readLine();
                    int code = proc.waitFor();
                    if (code == 0 && line != null && !line.trim().isEmpty()) {
                        mRootGpuText = "GPU " + line.trim();
                    } else {
                        mRootGpuUnavailable = true;
                        mRootGpuText = "";
                    }
                }
            } catch (Throwable ignored) {
                mRootGpuUnavailable = true;
                mRootGpuText = "";
            } finally {
                mRootGpuPending = false;
            }
        }, "OsdRootGpu").start();
    }

    /** utime + stime of this process, in 10 ms clock ticks; -1 when unreadable. */
    private static long readSelfCpuTicks() {
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/stat"))) {
            String stat = reader.readLine();
            if (stat == null) return -1L;
            // comm may contain spaces and parentheses, so split after the last ')'.
            int close = stat.lastIndexOf(')');
            if (close < 0 || close + 2 >= stat.length()) return -1L;
            String[] fields = stat.substring(close + 2).split(" ");
            // fields[0] is state (field 3); utime is field 14, stime field 15.
            if (fields.length < 13) return -1L;
            return Long.parseLong(fields[11]) + Long.parseLong(fields[12]);
        } catch (Throwable t) {
            return -1L;
        }
    }

    private static long readSelfRssKb() {
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/status"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("VmRSS:")) {
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length >= 2) return Long.parseLong(parts[1]);
                }
            }
        } catch (Throwable ignored) {
        }
        return -1L;
    }

    /**
     * Current draw, battery level and battery temperature. The current comes
     * from BatteryManager (the only unprivileged source); voltage only exists
     * on the sticky battery broadcast, so the two are combined here.
     */
    @SuppressWarnings("deprecation")
    private String readPowerLine(boolean showPower, boolean showBattery) {
        StringBuilder out = new StringBuilder(64);
        try {
            Intent battery = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            int voltageMv = battery != null
                    ? battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) : 0;
            int level = battery != null ? battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) : -1;
            int scale = battery != null ? battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100) : 100;
            int tenthsC = battery != null
                    ? battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) : 0;

            if (showPower) {
                BatteryManager manager = (BatteryManager) getSystemService(Context.BATTERY_SERVICE);
                int microAmps = 0;
                if (manager != null) {
                    try {
                        microAmps = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                    } catch (Throwable ignored) {
                        microAmps = 0;
                    }
                }
                if (microAmps == Integer.MIN_VALUE) microAmps = 0;
                if (microAmps != 0 && Math.abs(microAmps) < 20000) microAmps *= 1000;

                if (microAmps != 0 && voltageMv > 0) {
                    double milliwatts = Math.abs(microAmps) * (voltageMv / 1000.0) / 1000.0;
                    out.append(String.format(Locale.US, "%5.0fmW", Math.min(milliwatts, 99999.0)));
                } else {
                    out.append("   --mW");
                }
            }
            if (showBattery) {
                if (out.length() > 0) out.append(' ');
                if (level >= 0 && scale > 0) {
                    out.append(String.format(Locale.US, "BAT %3d%%", level * 100 / scale));
                } else {
                    out.append("BAT  --%");
                }
            }
            if (tenthsC > 0) {
                if (out.length() > 0) out.append(' ');
                out.append(String.format(Locale.US, "%4.1fC", Math.min(tenthsC / 10.0, 99.9)));
            } else {
                if (out.length() > 0) out.append(' ');
                out.append("--.-C");
            }
        } catch (Throwable ignored) {
        }
        return out.toString();
    }

    /**
     * Picks the Vulkan driver before SDL loads libmain.so; see DriverBridge.
     * When no driver can run the game, the error thrown here is shown by
     * SDLActivity in a dialog instead of the game closing without a word.
     */
    @Override
    public void loadLibraries() {
        String status = DriverBridge.initialize(this, mDriverMode);
        String reason = DriverBridge.unusableReason(status);
        writeLaunchReport(status, reason);
        if (reason != null) {
            throw new UnsatisfiedLinkError(reason
                    + "\n\nA report was saved to Android/data/" + getPackageName()
                    + "/files/" + LAUNCH_REPORT + ".");
        }
        super.loadLibraries();
        String activeDriver = mDriverMode;
        try {
            activeDriver = new org.json.JSONObject(status).optString("mode", mDriverMode);
        } catch (org.json.JSONException ignored) {
        }
        mGpuWatchdog = new GpuWatchdog(this, mDataRoot, mDriverMode + " -> " + activeDriver,
                mStartEpisode);
        if (mChineseTouchLabels) {
            try {
                TouchLabels.install();
            } catch (RuntimeException | UnsatisfiedLinkError e) {
                Log.w(TAG, "Using default touch labels", e);
            }
        }
        ensurePhoneVibrator();
        try {
            nativeInitPhoneVibration();
        } catch (UnsatisfiedLinkError ignored) {
        }
    }

    /**
     * Device, GPU and driver facts of this launch in the data folder, so a
     * player without adb can attach them to a bug report.
     */
    @SuppressWarnings("deprecation")
    private void writeLaunchReport(String driverStatus, String problem) {
        if (mDataRoot == null) return;
        StringBuilder report = new StringBuilder();
        String version = "?";
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            version = info.versionName + " (" + info.versionCode + ")";
        } catch (Exception ignored) {
        }
        report.append("Liberty Recompiled for Android ").append(version).append('\n');
        report.append("time: ").append(new java.util.Date()).append('\n');
        report.append("device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(", board ").append(Build.BOARD)
                .append(", hardware ").append(Build.HARDWARE).append(")\n");
        if (Build.VERSION.SDK_INT >= 31) {
            report.append("soc: ").append(Build.SOC_MANUFACTURER).append(' ')
                    .append(Build.SOC_MODEL).append('\n');
        }
        report.append("android: ").append(Build.VERSION.RELEASE).append(" (API ")
                .append(Build.VERSION.SDK_INT).append(")\n");
        report.append("abis: ").append(String.join(", ", Build.SUPPORTED_ABIS)).append('\n');
        try {
            report.append("page size: ")
                    .append(Os.sysconf(android.system.OsConstants._SC_PAGESIZE)).append('\n');
        } catch (Exception ignored) {
        }
        String kgsl = readFirstLine(new File("/sys/class/kgsl/kgsl-3d0/gpu_model"));
        report.append("kgsl gpu: ").append(kgsl != null ? kgsl : "(not readable or not Adreno)")
                .append('\n');
        report.append("driver.txt: ")
                .append(mDriverText == null ? "(none)" : "\"" + mDriverText + "\"")
                .append(" -> ").append(mDriverMode).append('\n');
        report.append("driver status: ").append(driverStatus).append('\n');
        if (mStartEpisode != null) report.append("start episode: ").append(mStartEpisode).append('\n');
        if (mDebugLog) {
            report.append("debug log: ")
                    .append(mDebugLogFile != null ? mDebugLogFile.getAbsolutePath() : "could not start")
                    .append('\n');
        }
        report.append("result: ").append(problem == null ? "driver usable, starting the game"
                : "cannot start: " + problem.replace('\n', ' ')).append('\n');
        try (OutputStream out = new FileOutputStream(new File(mDataRoot, LAUNCH_REPORT))) {
            out.write(report.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "writing the launch report failed", e);
        }
        Log.i(TAG, "launch report:\n" + report);
    }

    @Override
    protected SDLSurface createSDLSurface(Context context) {
        SDLSurface surface = super.createSDLSurface(context);
        if (mSurfaceWidth > 0 && mSurfaceHeight > 0) {
            surface.getHolder().setFixedSize(mSurfaceWidth, mSurfaceHeight);
            Log.i(TAG, "fixed surface " + mSurfaceWidth + "x" + mSurfaceHeight);
        }
        return surface;
    }

    @Override
    protected String[] getArguments() {
        return mArguments;
    }

    /**
     * SDL re-requests the orientation when it creates its window. It reads the
     * SDL_ORIENTATIONS hint from application-level SDL_ENV.* metadata only, so
     * the manifest's activity-level entry never reached it: with no hint and a
     * resizable window it asked for FULL_USER, and phones held upright turned
     * the game to portrait (seen on a moto edge 30 fusion and a Samsung).
     * The game is landscape only, in either direction.
     */
    @Override
    public void setOrientationBis(int w, int h, boolean resizable, String hint) {
        super.setOrientationBis(w, h, resizable, "LandscapeLeft LandscapeRight");
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        if (!hasFocus && mGpuWatchdog != null) mGpuWatchdog.setForeground(false);
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && mTouchResumed && mGpuWatchdog != null) mGpuWatchdog.setForeground(true);
        if (mTouchGyro != null) mTouchGyro.setActive(hasFocus && mTouchResumed);
        if (hasFocus) {
            hideSystemBars();
        }
    }

    // The launcher's performance test settings replace these cvars' lines in
    // args.txt for this run (the file itself is left as it is).
    private void applyPerformanceTestArguments(List<String> arguments) {
        Intent intent = getIntent();
        if (intent == null || !intent.hasExtra(EXTRA_SHADOWS_OFF)) return;
        boolean shadowsOff = intent.getBooleanExtra(EXTRA_SHADOWS_OFF, false);
        // 0 = off.
        int water = Math.max(0, Math.min(intent.getIntExtra(EXTRA_WATER_REFLECTION_INTERVAL, 1), 3));
        int environment =
                Math.max(0, Math.min(intent.getIntExtra(EXTRA_OTHER_REFLECTION_INTERVAL, 1), 3));
        arguments.removeIf(a -> a.startsWith("--gta4_native_shadow_interval")
                || a.startsWith("--gta4_native_water_reflection_interval")
                || a.startsWith("--gta4_native_environment_reflection_interval"));
        arguments.add("--gta4_native_shadow_interval=" + (shadowsOff ? 0 : 1));
        if (intent.hasExtra(EXTRA_GPU_TURBO)) {
            arguments.removeIf(a -> a.startsWith("--android_gpu_turbo"));
            arguments.add("--android_gpu_turbo=" + intent.getBooleanExtra(EXTRA_GPU_TURBO, false));
        }
        // Only adds: safe mode can also come from args.txt (scripts/regress.sh --safe).
        if (intent.getBooleanExtra(EXTRA_SAFE_MODE, false)) arguments.add("--gta4_safe_mode=true");
        if (intent.hasExtra(EXTRA_THERMAL_GUARD)) {
            arguments.removeIf(a -> a.startsWith("--android_thermal_guard"));
            arguments.add("--android_thermal_guard="
                    + intent.getBooleanExtra(EXTRA_THERMAL_GUARD, false));
        }
        if (intent.getBooleanExtra(EXTRA_HALF_DRAW_DISTANCE, false)) {
            // Fixed: the dynamic controller would lower it further.
            arguments.removeIf(a -> a.startsWith("--gta4_draw_distance_scale")
                    || a.startsWith("--gta4_dynamic_draw_distance="));
            arguments.add("--gta4_draw_distance_scale=0.5");
            arguments.add("--gta4_dynamic_draw_distance=false");
        }
        arguments.add("--gta4_native_water_reflection_interval=" + water);
        arguments.add("--gta4_native_environment_reflection_interval=" + environment);
    }

    private void prepareEnvironment() {
        File external = getExternalFilesDir(null);
        File dataRoot = external != null ? external : getFilesDir();
        mDataRoot = dataRoot;
        File resources = new File(getFilesDir(), RESOURCES);
        try {
            syncResources(this);
        } catch (IOException e) {
            Log.e(TAG, "copying bundled resources failed", e);
        }
        setenv("XDG_DATA_HOME", dataRoot.getAbsolutePath());
        setenv("HOME", dataRoot.getAbsolutePath());
        setenv("REX_RESOURCES_DIR", resources.getAbsolutePath());
        // Turnip's GMEM (tiled) mode loses ~15% on this renderer's many small
        // passes and resolves; direct system-memory rendering is faster on the
        // Adreno 650. env.txt may override it.
        setenv("TU_DEBUG", "sysmem");
        applyEnvironmentFile(new File(dataRoot, "env.txt"));
        try {
            PostFxSettings.prepare(this);
            setenv("LIBERTY_POSTFX_DIR", PostFxSettings.directory(this).getAbsolutePath());
        } catch (IOException error) {
            Log.w(TAG, "Could not initialize FX filters", error);
        }
        File argsFile = new File(dataRoot, "args.txt");
        if (!argsFile.isFile()) {
            // First launch: start from the tuned handheld profile bundled in
            // the APK; the copy stays editable next to LibertyRecomp/.
            try {
                copyAssetTree(getAssets(), DEFAULT_ARGS, argsFile);
            } catch (IOException e) {
                Log.e(TAG, "writing default args failed", e);
            }
        }
        migrateArguments(argsFile);
        migrateConfig(new File(new File(dataRoot, "LibertyRecomp"), "native.toml"));
        boolean zhLocale = isChineseLocale();
        List<String> arguments = new ArrayList<>(Arrays.asList(readArguments(argsFile)));
        String episode = getIntent() != null ? getIntent().getStringExtra(EXTRA_START_EPISODE) : null;
        if (isDirectEpisode(episode)) {
            mStartEpisode = episode;
            arguments.removeIf(a -> a.equals("--gta4_start_episode") || a.startsWith("--gta4_start_episode="));
            arguments.add("--gta4_start_episode=" + episode);
        }
        boolean verifyMenu = getIntent() != null && getIntent().getBooleanExtra(EXTRA_ZH_MENU, false);
        boolean zhMenu = arguments.contains("--zh_menu_preview=true") || verifyMenu;
        arguments.removeIf(a -> a.startsWith("--zh_menu_preview="));
        File zhPack = new File(resources, "zh_menu.bin");
        boolean preview = zhMenu && zhPack.length() == 5120;
        setenv("LIBERTY_ZH_MENU", preview ? zhPack.getAbsolutePath() : "");
        if (zhMenu) Log.i(TAG, "zh-menu: preview=" + preview + " bytes=" + zhPack.length());
        // Full Chinese pack: opt-in via --zh_full=true or the launcher extra, and
        // enabled automatically on Chinese system locales unless explicitly turned off.
        Boolean argZhFull = null;
        for (String arg : arguments) {
            if (arg.startsWith("--zh_full=")) {
                argZhFull = Boolean.valueOf("true".equals(arg.substring("--zh_full=".length()).trim()));
            }
        }
        boolean zhFull;
        if (getIntent() != null && getIntent().hasExtra(EXTRA_ZH_FULL)) {
            zhFull = getIntent().getBooleanExtra(EXTRA_ZH_FULL, false);
        } else if (argZhFull != null) {
            zhFull = argZhFull.booleanValue();
        } else {
            zhFull = !zhMenu && zhLocale;
        }
        arguments.removeIf(a -> a.startsWith("--zh_full="));
        File zhFullPack = new File(resources, "zh_full.bin");
        boolean full = zhFull && zhFullPack.isFile() && zhFullPack.length() > 1024;
        setenv("LIBERTY_ZH_FULL", full ? zhFullPack.getAbsolutePath() : "");
        File zhOverlayPack = new File(resources, "zh_overlay.bin");
        boolean overlay = full && zhOverlayPack.isFile() && zhOverlayPack.length() > 1024;
        setenv("LIBERTY_ZH_OVERLAY", overlay ? zhOverlayPack.getAbsolutePath() : "");
        if (zhLocale) {
            boolean hasDefaultSubtitlesArg = false;
            for (String arg : arguments) {
                if (arg.startsWith("--gta4_default_subtitles=")) {
                    hasDefaultSubtitlesArg = true;
                    break;
                }
            }
            if (!hasDefaultSubtitlesArg) {
                arguments.add("--gta4_default_subtitles=true");
            }
        }
        if (zhFull) Log.i(TAG, "zh-full: enabled=" + full + " bytes=" + zhFullPack.length());
        mOsdEnabled = !arguments.contains("--osd=false");
        mOsdShowFps = !arguments.contains("--osd_fps=false");
        mOsdShowCpu = !arguments.contains("--osd_cpu=false");
        mOsdShowRam = !arguments.contains("--osd_ram=false");
        mOsdShowPower = !arguments.contains("--osd_power=false");
        mOsdShowBattery = !arguments.contains("--osd_battery=false");
        mOsdShowAudio = !arguments.contains("--osd_audio=false");
        mOsdShowRootGpu = arguments.contains("--osd_root_gpu=true");
        arguments.removeIf(a -> a.startsWith("--osd_"));
        // "Play (Debug Log)" from the launcher: the runtime logs at info level
        // and the whole process log is recorded into files/debug_logs/.
        applyPerformanceTestArguments(arguments);
        mDebugLog = getIntent() != null && getIntent().getBooleanExtra(EXTRA_DEBUG_LOG, false);
        applyDiagnostics(arguments, mDebugLog);
        if (verifyMenu && preview) {
            arguments.removeIf(a -> a.startsWith("--diagnostics"));
            arguments.add("--diagnostics=true");
            arguments.add("--diagnostics_categories=logging,native-profiler");
        }
        if (mDebugLog) mDebugLogFile = DebugLog.start(dataRoot);
        addInstallSources(this, new File(dataRoot, "install"), arguments);
        for (int i = arguments.size() - 1; i >= 0; --i) {
            String argument = arguments.get(i);
            if (!argument.startsWith(SURFACE_ARGUMENT)) continue;
            arguments.remove(i);  // Java-side setting; the runtime does not know it.
            String[] size = argument.substring(SURFACE_ARGUMENT.length()).split("x");
            try {
                if (size.length == 2) {
                    mSurfaceWidth = Integer.parseInt(size[0].trim());
                    mSurfaceHeight = Integer.parseInt(size[1].trim());
                }
            } catch (NumberFormatException e) {
                Log.w(TAG, "bad " + argument);
            }
        }
        mChineseTouchLabels = (zhLocale || zhFull) && arguments.contains("--gta4_touch_layout=context");
        mTouchGyro = TouchGyroscope.fromArguments(this, arguments);
        mEnableTouchPanel = arguments.contains("--gta4_touch_layout=context")
                && !arguments.contains("--touch_controls=off");
        mLibertyTouchLayout = arguments.contains("--gta4_touch_layout=liberty")
                || arguments.stream().noneMatch(a -> a.startsWith("--gta4_touch_layout="));
        mArguments = arguments.toArray(new String[0]);
        String driver = readFirstLine(new File(dataRoot, "driver.txt"));
        mDriverText = driver;
        String lower = driver == null ? "" : driver.toLowerCase(Locale.ROOT);
        if (lower.startsWith(DriverBridge.CUSTOM_PREFIX)) {
            mDriverMode = DriverBridge.CUSTOM_PREFIX
                    + driver.substring(DriverBridge.CUSTOM_PREFIX.length()).trim();
        } else if (lower.equals(DriverBridge.SYSTEM)) {
            mDriverMode = DriverBridge.SYSTEM;
        } else if (lower.equals(DriverBridge.DIMENSITY)) {
            mDriverMode = DriverBridge.DIMENSITY;
        } else if (lower.isEmpty()) {
            mDriverMode = isSystemPreferredDevice() ? DriverBridge.SYSTEM : DriverBridge.TURNIP;
        } else if (!lower.equals(DriverBridge.TURNIP)) {
            Log.w(TAG, "unknown driver.txt value \"" + driver + "\", using Turnip");
        }
        if (getIntent() != null && getIntent().getBooleanExtra(EXTRA_SYSTEM_DRIVER_RETRY, false)) {
            mDriverMode = DriverBridge.SYSTEM;
        }
        Log.i(TAG, "data=" + dataRoot + " resources=" + resources
                + " args=" + mArguments.length + " driver=" + mDriverMode);
    }

    /** Adreno 8xx or non-Adreno GPUs prefer the device's system Vulkan driver by default. */
    static boolean isSystemPreferredDevice() {
        if (!new File("/dev/kgsl-3d0").exists() && !new File("/sys/class/kgsl").exists()) {
            return true;
        }
        String gpu = readFirstLine(new File("/sys/class/kgsl/kgsl-3d0/gpu_model"));
        return gpu != null && java.util.regex.Pattern.compile("Adreno.*?8\\d\\d").matcher(gpu).find();
    }

    /**
     * Optional NAME=value lines (e.g. Turnip's TU_DEBUG) exported before the
     * Vulkan driver loads; '#' starts a comment.
     */
    private static void applyEnvironmentFile(File file) {
        if (!file.isFile()) {
            return;
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = cleanLine(line);
                int equals = line.indexOf('=');
                if (line.isEmpty() || line.startsWith("#") || equals <= 0) {
                    continue;
                }
                String name = line.substring(0, equals).trim();
                String value = line.substring(equals + 1).trim();
                setenv(name, value);
                Log.i(TAG, "env " + name + "=" + value);
            }
        } catch (IOException e) {
            Log.e(TAG, "reading " + file + " failed", e);
        }
    }

    /**
     * The SDL file picker returns content:// URIs the installer cannot read, so
     * sources are taken from files/install/ (writable over USB without any
     * storage permission): the first *.iso is the disc, any other file the
     * title update. Explicit --install_* lines in args.txt win.
     */
    private static void addInstallSources(Context context, File dir, List<String> arguments) {
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return;
        }
        for (String argument : arguments) {
            if (argument.startsWith("--install_")) {
                return;
            }
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        File disc = null;
        File update = null;
        for (File file : files) {
            if (!file.isFile() || file.getName().startsWith(".")) {
                continue;
            }
            if (file.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".iso")) {
                if (disc == null) disc = file;
            } else if (update == null || file.length() > update.length()) {
                update = file;
            }
        }
        if (disc != null && update == null) {
            update = Installer.syncBundledUpdate(context);
        }
        if (disc != null) {
            arguments.add("--install_game_source=" + disc.getAbsolutePath());
            Log.i(TAG, "install disc " + disc);
        }
        if (update != null) {
            arguments.add("--install_update_source=" + update.getAbsolutePath());
            Log.i(TAG, "install title update " + update);
        }
    }

    private static boolean isChineseLocale() {
        String lang = Locale.getDefault().getLanguage();
        return lang != null && lang.startsWith("zh");
    }

    private static void setenv(String name, String value) {
        try {
            Os.setenv(name, value, true);
        } catch (ErrnoException e) {
            Log.e(TAG, "setenv " + name + " failed", e);
        }
    }

    /**
     * Re-copies the bundled resources into files/Resources whenever the
     * installed APK changes, and returns that folder. Shared with the
     * launcher's installer, which needs the RPF key from it.
     */
    static synchronized File syncResources(Context context) throws IOException {
        File target = new File(context.getFilesDir(), RESOURCES);
        String stamp;
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            stamp = info.versionCode + ":" + info.lastUpdateTime;
        } catch (Exception e) {
            stamp = "unknown";
        }
        File stampFile = new File(target, RESOURCES_STAMP);
        if (stamp.equals(readFirstLine(stampFile))) {
            return target;
        }
        deleteRecursively(target);
        copyAssetTree(context.getAssets(), RESOURCES, target);
        try (OutputStream out = new FileOutputStream(stampFile)) {
            out.write(stamp.getBytes(StandardCharsets.UTF_8));
        }
        Log.i(TAG, "bundled resources copied to " + target);
        return target;
    }

    private static void copyAssetTree(AssetManager assets, String path, File target)
            throws IOException {
        String[] children = assets.list(path);
        if (children == null || children.length == 0) {
            File parent = target.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("cannot create " + parent);
            }
            try (InputStream in = assets.open(path);
                 OutputStream out = new FileOutputStream(target)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                }
            }
            return;
        }
        if (!target.isDirectory() && !target.mkdirs()) {
            throw new IOException("cannot create " + target);
        }
        for (String child : children) {
            copyAssetTree(assets, path + "/" + child, new File(target, child));
        }
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "cannot delete " + file);
        }
    }

    private static String readFirstLine(File file) {
        if (!file.isFile()) {
            return null;
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            return line == null ? null : cleanLine(line);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Trims a line of a settings file, including the byte-order mark some
     * editors (Windows Notepad among them) put at the start of a file.
     */
    private static String cleanLine(String line) {
        return line.replace("\uFEFF", "").trim();
    }

    /**
     * Earlier defaults replaced in args.txt files copied by older versions.
     * Only the exact old line is rewritten; edited values are left alone.
     */
    private static final String[][] ARGUMENT_MIGRATIONS = {
            // 0.5.7.9: dynamic draw distance floor 0.80 (0.75 broke dynamic
            // shadows; 0.85 was an interim default of test builds).
            {"--gta4_dynamic_draw_distance_min=0.75", "--gta4_dynamic_draw_distance_min=0.80"},
            {"--gta4_dynamic_draw_distance_min=0.85", "--gta4_dynamic_draw_distance_min=0.80"},
            // 0.5.9.1: the in-game Display menu owns these settings (their
            // Android defaults are now built in). Copied default lines
            // outranked its saved choices on every launch; a null target drops
            // the line. Edited values stay.
            {"--gta4_native_upscaler=native", null},
            {"--gta4_native_anti_aliasing=fxaa", null},
            {"--gta4_draw_distance_scale=1.0", null},
            {"--gta4_shadow_map_base_size=256", null},
            {"--gta4_reflection_resolution=original", null},
            {"--gta4_frame_limit=30", null},
            {"--gta4_motion_blur=false", null},
            {"# Native 720p (the console's resolution); the presenter scales it to the panel.", null},
            {"--gta4_output_height_cap=720", null},
            {"# 30 FPS with VSync: 30 divides the 60 Hz panel evenly.", null},
            {"--gta4_present_mode=vsync", null},
            {"--gta4_fsr1_quality=quality", null},
    };

    /**
     * Lines the runtime saved into its config from those old launch defaults
     * (it saves every non-default value); the Display menu never writes them.
     * native.toml's cap kept capping the menu's resolution choice at 720 lines.
     */
    private static final String[] CONFIG_LINE_REMOVALS = {
            "gta4_output_height_cap = 720",
    };

    /**
     * Saved values reset once, on the first launch of 0.5.9.1: until then the
     * launch defaults overrode them, so a heavy choice made in the Display
     * menu never took effect (a 1024 shadow base is a 5120x5120 atlas, ~10
     * FPS on an Adreno 650). Afterwards the menu's choices apply and stay.
     */
    private static final String[] CONFIG_ONE_TIME_RESETS = {
            "gta4_shadow_map_base_size", "gta4_reflection_resolution",
    };
    private static final String CONFIG_RESET_MARKER = ".display_settings_0591";

    private static void migrateConfig(File file) {
        if (!file.isFile()) return;
        try {
            List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
            boolean changed = false;
            for (String removal : CONFIG_LINE_REMOVALS) {
                changed |= lines.removeIf(line -> cleanLine(line).equals(removal));
            }
            File marker = new File(file.getParentFile(), CONFIG_RESET_MARKER);
            if (!marker.exists()) {
                for (String key : CONFIG_ONE_TIME_RESETS) {
                    changed |= lines.removeIf(line -> {
                        String clean = cleanLine(line);
                        return clean.startsWith(key + " =") || clean.startsWith(key + "=");
                    });
                }
                try {
                    marker.createNewFile();
                } catch (IOException e) {
                    Log.w(TAG, "cannot create " + marker, e);
                }
            }
            if (changed) {
                Files.write(file.toPath(), lines, StandardCharsets.UTF_8);
                Log.i(TAG, "removed old launch defaults from " + file);
            }
        } catch (IOException e) {
            Log.w(TAG, "cannot update " + file, e);
        }
    }

    // Debug logging overrides this launch only. Keep the counters feeding the
    // OSD on both debug launches and first launch with the bundled defaults.
    private static void applyDiagnostics(List<String> arguments, boolean debugLog) {
        if (debugLog) {
            arguments.removeIf(a -> a.startsWith("--diagnostics") || a.startsWith("--log_level=")
                    || a.startsWith("--log_flush_interval="));
            arguments.add("--log_level=info");
            arguments.add("--log_flush_interval=1");
        } else {
            for (String argument : arguments) {
                if (argument.startsWith("--diagnostics")) return;
            }
        }
        arguments.add("--diagnostics=true");
        arguments.add(arguments.contains("--osd=false")
                ? "--diagnostics_categories=logging"
                : "--diagnostics_categories=logging,native-profiler");
    }

    private static void migrateArguments(File file) {
        if (!file.isFile()) return;
        try {
            List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
            // Current profiles deliberately set native, 30 FPS and VSync.
            // Older launcher saves predate the marker, but include the unified AA flag.
            for (String raw : lines) {
                String line = cleanLine(raw);
                if (line.equals(LAUNCHER_SETTINGS_MARKER)
                        || line.startsWith("--gta4_native_anti_aliasing_unified=")) return;
            }
            boolean changed = false;
            for (int i = lines.size() - 1; i >= 0; --i) {
                for (String[] migration : ARGUMENT_MIGRATIONS) {
                    if (cleanLine(lines.get(i)).equals(migration[0])) {
                        if (migration[1] == null) {
                            lines.remove(i);
                        } else {
                            lines.set(i, migration[1]);
                        }
                        changed = true;
                        break;
                    }
                }
            }
            if (changed) {
                Files.write(file.toPath(), lines, StandardCharsets.UTF_8);
                Log.i(TAG, "updated old defaults in " + file);
            }
        } catch (IOException e) {
            Log.w(TAG, "cannot update " + file, e);
        }
    }

    /** One argument per line; blank lines and lines starting with '#' are skipped. */
    private static String[] readArguments(File file) {
        List<String> arguments = new ArrayList<>();
        if (file.isFile()) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = cleanLine(line);
                    if (!line.isEmpty() && !line.startsWith("#")) {
                        arguments.add(line);
                    }
                }
            } catch (IOException e) {
                Log.w(TAG, "cannot read " + file, e);
            }
        }
        return arguments.toArray(new String[0]);
    }

    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }
}

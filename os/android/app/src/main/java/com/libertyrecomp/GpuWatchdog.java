package com.libertyrecomp;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Process;
import android.os.SystemClock;
import android.util.AtomicFile;
import android.util.Log;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Records stalled game or Vulkan work independently of the game and UI threads. */
final class GpuWatchdog {
    static final String REPORT_NAME = "gpu_stall.txt";
    static final String GAME_REPORT_NAME = "game_stall.txt";
    static final String PROGRESS_NAME = "game_progress.txt";
    static final String PLAYER_REPORT_NAME = "game_exit_snapshot.txt";
    private static final String TAG = "LibertyGpuWatchdog";
    private final Activity game;
    private final File dataRoot;
    private final String driverMode;
    private final String startEpisode;
    private final String launchTime = new Date().toString();
    private final GameProgressWatch progress = new GameProgressWatch();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private volatile long foregroundSince = -1;

    GpuWatchdog(Activity game, File dataRoot, String driverMode, String startEpisode) {
        this.game = game;
        this.dataRoot = dataRoot;
        this.driverMode = driverMode;
        this.startEpisode = startEpisode;
        timer.scheduleWithFixedDelay(this::check, 1, 1, TimeUnit.SECONDS);
    }

    void setForeground(boolean foreground) {
        if (foreground != (foregroundSince >= 0)) {
            foregroundSince = foreground ? SystemClock.uptimeMillis() : -1;
        }
    }

    void stop() {
        setForeground(false);
        timer.shutdown();
    }

    private static native String nativeFailure(long foregroundMillis);
    private static native long[] nativeGameProgress();

    private void check() {
        long started = foregroundSince;
        if (started < 0) return;
        long now = SystemClock.uptimeMillis();
        final String gpuFailure;
        final long[] counts;
        try {
            gpuFailure = nativeFailure(now - started);
            counts = nativeGameProgress();
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "Native game watchdog unavailable", e);
            stop();
            return;
        }
        if (foregroundSince != started || counts == null) return;

        progress.sample(started, now, counts);
        String warning = progress.stalled(now, GameProgressWatch.REPORT_MS);
        if (progress.checkpointDue(now, warning != null)) {
            String detail = warning == null ? "cutscene progress" : "observed stall: " + warning;
            if (write(new AtomicFile(new File(dataRoot, PROGRESS_NAME)), report(detail, now))) {
                progress.checkpointWritten(now, warning != null);
            }
        }
        String gameFailure = progress.stalled(now, GameProgressWatch.RECOVER_MS);
        if (gpuFailure == null && gameFailure == null) return;

        boolean gpu = gpuFailure != null;
        String detail = gpu ? "kind: gpu\n" + gpuFailure : "kind: game\n" + gameFailure;
        String report = report(detail, now);
        Log.e(TAG, report);
        write(new AtomicFile(new File(dataRoot, gpu ? REPORT_NAME : GAME_REPORT_NAME)), report);
        if (foregroundSince != started) return;
        AtomicFile notice = noticeFile(game);
        write(notice, report);
        if (foregroundSince != started) {
            notice.delete();
            return;
        }
        returnToLauncher();
    }

    void returnWithPlayerSnapshot() {
        // SDL's ordinary exit can wait for the native thread. This command is
        // explicitly requested by a player reproducing a stall in debug mode.
        if (timer.isShutdown()) return;
        timer.execute(() -> {
            long now = SystemClock.uptimeMillis();
            long[] counts = nativeGameProgress();
            if (counts != null) {
                progress.sample(foregroundSince, now, counts);
                String text = report("kind: player-requested exit snapshot", now);
                write(new AtomicFile(new File(dataRoot, PLAYER_REPORT_NAME)), text);
            }
            returnToLauncher();
        });
    }

    private void returnToLauncher() {
        try {
            game.startActivity(new Intent(game, LauncherActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not bring the launcher forward", e);
        } finally {
            Process.killProcess(Process.myPid());
        }
    }

    private String report(String detail, long now) {
        return "time: " + new Date() + "\nlaunch: " + launchTime
                + "\npid: " + Process.myPid() + "\ndriver: " + driverMode + "\n"
                + (startEpisode == null ? "" : "start episode: " + startEpisode + "\n")
                + detail + "\n" + progress.describe(now);
    }

    private static AtomicFile noticeFile(Context context) {
        return new AtomicFile(new File(context.getFilesDir(), "gpu_stall_pending.txt"));
    }

    private static boolean write(AtomicFile file, String report) {
        FileOutputStream out = null;
        try {
            out = file.startWrite();
            out.write(report.getBytes(StandardCharsets.UTF_8));
            file.finishWrite(out);
            return true;
        } catch (IOException e) {
            file.failWrite(out);
            Log.w(TAG, "Could not write " + file.getBaseFile().getName(), e);
            return false;
        }
    }

    static boolean hasNotice(Context context) {
        return noticeFile(context).getBaseFile().isFile();
    }

    static String takeNotice(Context context) {
        AtomicFile file = noticeFile(context);
        try {
            String report = new String(file.readFully(), StandardCharsets.UTF_8);
            file.delete();
            return report;
        } catch (FileNotFoundException ignored) {
            return null;
        } catch (IOException e) {
            Log.w(TAG, "Could not read the recovery notice", e);
            return null;
        }
    }
}

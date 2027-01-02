package com.libertyrecomp;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The first screen of the app: game status and installation, the Vulkan
 * driver choice and Play.
 *
 * <p>The driver has to be chosen before the game loads any native code
 * (DriverBridge sets it up once per process), so this is a plain Android
 * screen, and the game runs in its own process ({@code :game}). Play ends a
 * game process left from an earlier session first, so the selected driver
 * always takes effect.</p>
 *
 * <p>The choice is stored in {@code driver.txt}, which LibertyActivity reads:
 * {@code turnip} (bundled), {@code system}, {@code dimensity}, or {@code custom:NAME} for a
 * driver package imported from a .zip into {@code files/drivers/NAME/}.</p>
 */
public class LauncherActivity extends Activity {

    private static final String TAG = "LibertyLauncher";
    private static final int REQUEST_DRIVER_ZIP = 1;
    private static final String GAME_PROCESS_SUFFIX = ":game";
    /** Largest driver package accepted, unpacked. */
    private static final long MAX_DRIVER_BYTES = 256L * 1024 * 1024;

    /** Requests for the four installation sources: REQUEST_SOURCE + row index. */
    private static final int REQUEST_SOURCE = 10;
    /** Requests for folder selection per source: REQUEST_SOURCE_TREE + row index. */
    private static final int REQUEST_SOURCE_TREE = 20;
    private static final int REQUEST_SAVE_EXPORT = 30;
    private static final int REQUEST_SAVE_IMPORT = 31;
    private static final int REQUEST_TOUCH_EXPORT = 32;
    private static final int REQUEST_TOUCH_IMPORT = 33;
    private static final int REQUEST_POST_FX_IMPORT = 34;
    private List<SaveManager.SaveSlotInfo> mPendingSaveExportSlots;
    private android.app.Dialog mSaveManagerDialog;
    private LinearLayout mSaveListContainer;
    private TextView mSaveTargetXuidView;
    private Button mSaveExportAllBtn;
    private static final int SOURCE_GAME = 0;
    private static final int SOURCE_UPDATE = 1;
    private static final int SOURCE_TLAD = 2;
    private static final int SOURCE_TBOGT = 3;
    private static boolean isZh() {
        String lang = Locale.getDefault().getLanguage();
        return lang != null && lang.startsWith("zh");
    }

    private static String tr(String zh, String en) {
        return isZh() ? zh : en;
    }

    private static String[] sourceLabels() {
        return new String[] {
                tr("1. 本体游戏（美版 .iso / 文件夹）", "1. Base game (USA .iso / folder)"),
                tr("2. Title Update 8（0.0.8.5 补丁）", "2. Title Update 8 (0.0.8.5)"),
                tr("3. 失落与诅咒 TLAD（DLC 文件）", "3. The Lost and Damned (TLAD DLC)"),
                tr("4. 夜生活之曲 TBoGT（DLC 文件）", "4. The Ballad of Gay Tony (TBoGT DLC)")
        };
    }

    private File mDataRoot;
    private RadioGroup mDrivers;
    private TextView mDriverNote;
    private android.widget.ImageButton mPlay;
    private Button mRemove;
    private final List<String> mDriverModes = new ArrayList<>();
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private boolean mBusy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // The app icon over a running game: some home screens start a second
        // launcher on top of the task instead of bringing it forward. Step
        // aside so the game underneath comes back.
        Intent launch = getIntent();
        if (!isTaskRoot() && launch != null && Intent.ACTION_MAIN.equals(launch.getAction())
                && launch.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            finish();
            return;
        }
        File external = getExternalFilesDir(null);
        mDataRoot = external != null ? external : getFilesDir();
        setContentView(buildLayout());
        hideSystemBars();
        mPlay.requestFocus();
        new Thread(() -> {
            File bundledTu8 = Installer.syncBundledUpdate(this);
            boolean loaded = Installer.load(this);
            mMain.post(() -> {
                mBundledUpdatePath = bundledTu8 != null && bundledTu8.isFile()
                        ? bundledTu8.getAbsolutePath() : null;
                mInstallerReady = loaded;
                refreshInstall();
            });
        }, "InstallerLoad").start();
        // `am start ... --ez play true` (the development scripts) goes
        // straight into the game with the current driver choice.
        if (savedInstanceState == null && !GpuWatchdog.hasNotice(this)
                && getIntent().getBooleanExtra("play", false)) play(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshDrivers();
        refreshStatus();
        showRecoveryNotice();
        if (mInstallerReady) refreshInstall();
        refreshCrash();
        refreshSettingsSummary();
        mMain.removeCallbacks(mStopDebugLog);
        mMain.postDelayed(mStopDebugLog, 10000);
    }

    private void showRecoveryNotice() {
        String report = GpuWatchdog.takeNotice(this);
        if (report == null) return;
        getIntent().removeExtra("play");
        boolean gameStall = report.contains("\nkind: game\n");
        String title = gameStall ? tr("游戏无响应", "Game stopped responding")
                : tr("GPU 无响应", "GPU stopped responding");
        String message = gameStall
                ? tr("游戏进程已结束。可用「一键分享日志包」导出卡死记录。",
                        "The game process ended. Use Share log bundle to export the stall report.")
                : tr("游戏已退出。可用系统 Vulkan 驱动重试本次启动。",
                        "The game stopped. You can retry this launch with the system Vulkan driver.");
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message + "\n\n" + report.trim())
                .setNegativeButton(tr("关闭", "Close"), null);
        if (!gameStall) {
            String episode = report.contains("\nstart episode: tlad\n") ? "tlad"
                    : report.contains("\nstart episode: tbogt\n") ? "tbogt" : null;
            dialog.setPositiveButton(tr("用系统驱动重试", "Retry with system driver"),
                    (closed, which) -> play(false, true, episode));
        }
        dialog.show();
    }

    // Only once the game process is gone: a running game keeps recording.
    private final Runnable mStopDebugLog = () -> new Thread(() -> {
        if (!gameProcessRunning()) DebugLog.stopLeftovers(mDataRoot);
    }, "DebugLogStop").start();

    @Override
    protected void onPause() {
        super.onPause();
        mMain.removeCallbacks(mStopDebugLog);
    }

    private boolean gameProcessRunning() {
        ActivityManager manager = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        List<ActivityManager.RunningAppProcessInfo> processes =
                manager != null ? manager.getRunningAppProcesses() : null;
        if (processes == null) return false;
        String game = getPackageName() + GAME_PROCESS_SUFFIX;
        for (ActivityManager.RunningAppProcessInfo info : processes) {
            if (game.equals(info.processName)) return true;
        }
        return false;
    }

    /** Project repository provenance, authors, translation group, and Android adapters. */
    private View buildGithubFooter() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        box.setBackground(rounded(color(R.color.picker_card), dp(10)));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_github);
        header.addView(mark, new LinearLayout.LayoutParams(dp(15), dp(15)));
        TextView heading = text(tr("项目仓库与鸣谢", "Repository & Credits"), 13, R.color.picker_text);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        hp.leftMargin = dp(6);
        header.addView(heading, hp);
        TextView linkHint = text("GitHub ↗", 11, R.color.picker_muted);
        header.addView(linkHint);
        box.addView(header);

        TextView credits = text(tr(
                "仓库来源：froz3ncore/LibertyRecompAndroid（Fork 自 vaduur/LibertyRecompAndroid · 原项目 OZORDI/LibertyRecomp）\n"
                        + "作者与维护：vaduur（上游移植）· froz3ncore / adrianluora（本测试分支）\n"
                        + "汉化组：GTA4 无名汉化组   ·   汉化修缮：一串猫（Xbox 360 版）\n"
                        + "汉化注入与修改器适配：本分支（中文渲染注入、高通音频与内置修改器）",
                "Repo: froz3ncore/LibertyRecompAndroid (fork of vaduur/LibertyRecompAndroid · upstream OZORDI/LibertyRecomp)\n"
                        + "Authors: vaduur (upstream) · froz3ncore / adrianluora (this fork)\n"
                        + "Translation: GTA4 Wuming Team · X360 revision: YiChuanMao\n"
                        + "Android localization & trainer adapter: this fork"),
                11, R.color.picker_muted);
        box.addView(credits, matchWrap(dp(6)));

        box.setFocusable(true);
        box.setOnClickListener(v -> showCreditsDialog());
        return box;
    }

    private void showCreditsDialog() {
        String[] labels = {
                "froz3ncore/LibertyRecompAndroid",
                "vaduur/LibertyRecompAndroid（上游）",
                "OZORDI/LibertyRecomp（核心）",
                "一串猫（Bilibili 汉化修缮主页）"
        };
        String[] urls = {
                "https://github.com/froz3ncore/LibertyRecompAndroid",
                "https://github.com/vaduur/LibertyRecompAndroid",
                "https://github.com/OZORDI/LibertyRecomp",
                "https://space.bilibili.com/147160348"
        };
        new AlertDialog.Builder(this)
                .setTitle(tr("项目来源与鸣谢", "Repository & Credits"))
                .setItems(labels, (d, which) -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(urls[which])));
                    } catch (Exception e) {
                        toast(urls[which]);
                    }
                })
                .setNegativeButton(tr("关闭", "Close"), null)
                .show();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mMain.removeCallbacksAndMessages(null);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    // ----------------------------------------------------------------- layout

    private TextView mStatus;
    private TextView mLastLaunch;
    private TextView mGraphicsSummary;
    private Button mTouchLayout;

    private View buildLayout() {
        int pad = dp(20);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(color(R.color.picker_bg));
        root.setPadding(pad, pad, pad, pad);

        // Left: banner, status, Play.
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setGravity(Gravity.CENTER_HORIZONTAL);
        ImageView banner = new ImageView(this);
        banner.setImageResource(R.drawable.launcher_banner);
        banner.setAdjustViewBounds(true);
        banner.setScaleType(ImageView.ScaleType.FIT_CENTER);
        // On wide panels (20:9, 21:9) the column is wider, the banner grows
        // taller and pushes the rest off screen: keep it to a quarter of the
        // height; adjustViewBounds keeps the aspect ratio.
        banner.setMaxHeight(getResources().getDisplayMetrics().heightPixels / 4);
        left.addView(banner, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView version = text(versionLine(), 13, R.color.picker_muted);
        version.setGravity(Gravity.CENTER);
        left.addView(version, matchWrap(dp(6)));

        mStatus = text("", 15, R.color.picker_text);
        mStatus.setGravity(Gravity.CENTER);
        left.addView(mStatus, matchWrap(dp(14)));

        left.addView(buildCrashCard(), matchWrap(dp(12)));

        mLastLaunch = text("", 13, R.color.picker_error);
        mLastLaunch.setGravity(Gravity.CENTER);
        mLastLaunch.setMaxLines(4);
        mLastLaunch.setEllipsize(android.text.TextUtils.TruncateAt.END);
        left.addView(mLastLaunch, matchWrap(dp(8)));

        // "Play" in the logo's typeface, drawn into play_label.png (the font
        // itself is not redistributable, so it does not ship in the APK).
        mPlay = new android.widget.ImageButton(this);
        mPlay.setImageResource(R.drawable.play_label);
        mPlay.setScaleType(ImageView.ScaleType.FIT_CENTER);
        mPlay.setPadding(dp(14), dp(18), dp(14), dp(18));
        mPlay.setBackground(focusBackground(0xFFE6E6E6));
        mPlay.setContentDescription("Play");
        mPlay.setFocusable(true);
        mPlay.setOnClickListener(v -> play(false));
        LinearLayout.LayoutParams playParams = new LinearLayout.LayoutParams(dp(260), dp(72));
        playParams.topMargin = dp(18);
        left.addView(mPlay, playParams);

        Button episodes = button(tr("直接进入资料片", "Play an episode"), false);
        episodes.setOnClickListener(v -> showEpisodeLaunch());
        LinearLayout.LayoutParams episodeParams = new LinearLayout.LayoutParams(dp(260), dp(44));
        episodeParams.topMargin = dp(10);
        left.addView(episodes, episodeParams);

        Button debugPlay = button(tr("启动游戏（调试日志）", "Play (Debug Log)"), false);
        debugPlay.setOnClickListener(v -> play(true));
        LinearLayout.LayoutParams debugParams = new LinearLayout.LayoutParams(dp(260), dp(44));
        debugParams.topMargin = dp(10);
        left.addView(debugPlay, debugParams);

        Button shareLogs = button(tr("一键分享错误日志", "Share error & debug logs"), false);
        shareLogs.setOnClickListener(v -> shareDiagnostics());
        LinearLayout.LayoutParams shareLogsParams = new LinearLayout.LayoutParams(dp(260), dp(44));
        shareLogsParams.topMargin = dp(8);
        left.addView(shareLogs, shareLogsParams);

        mTouchLayout = button(tr("操控选项", "Control options"), false);
        mTouchLayout.setOnClickListener(v -> showTouchSettings());
        LinearLayout.LayoutParams touchParams = new LinearLayout.LayoutParams(dp(260), dp(48));
        touchParams.topMargin = dp(10);
        left.addView(mTouchLayout, touchParams);

        Button graphics = button(tr("画面与运行设置", "Graphics & tuning settings"), false);
        graphics.setOnClickListener(v -> showGraphicsSettings());
        LinearLayout.LayoutParams graphicsParams = new LinearLayout.LayoutParams(dp(260), dp(44));
        graphicsParams.topMargin = dp(10);
        left.addView(graphics, graphicsParams);

        mGraphicsSummary = text("", 11, R.color.picker_muted);
        mGraphicsSummary.setGravity(Gravity.CENTER);
        left.addView(mGraphicsSummary, matchWrap(dp(4)));

        Button perfTest = button(tr("性能测试实验选项", "Performance test settings"), false);
        perfTest.setOnClickListener(v -> showPerformanceTestSettings());
        LinearLayout.LayoutParams perfParams = new LinearLayout.LayoutParams(dp(260), dp(44));
        perfParams.topMargin = dp(10);
        left.addView(perfTest, perfParams);

        Button saveManager = button(tr("存档管理（导入/导出）", "Save Manager (Import / Export)"), false);
        saveManager.setOnClickListener(v -> showSaveManager());
        LinearLayout.LayoutParams saveMgrParams = new LinearLayout.LayoutParams(dp(260), dp(44));
        saveMgrParams.topMargin = dp(8);
        left.addView(saveManager, saveMgrParams);

        TextView debugNote = text(tr(
                "调试日志保存于 Android/data/" + getPackageName() + "/files/" + DebugLog.DIRECTORY + "/。",
                "The debug log is saved to Android/data/" + getPackageName()
                        + "/files/" + DebugLog.DIRECTORY + "/. Attach the newest one when you open an issue "
                        + "on GitHub."), 11, R.color.picker_muted);
        debugNote.setGravity(Gravity.CENTER);
        left.addView(debugNote, matchWrap(dp(6)));

        TextView hint = text(tr("A：选择   B：返回   Start：开始游戏", "A: select   B: back   Start: play"),
                12, R.color.picker_muted);
        hint.setGravity(Gravity.CENTER);
        left.addView(hint, matchWrap(dp(10)));

        left.addView(buildGithubFooter(), matchWrap(dp(16)));

        ScrollView leftScroll = new ScrollView(this);
        leftScroll.addView(left);
        // Focusing Play scrolls the column down to it; start at the banner.
        leftScroll.post(() -> leftScroll.scrollTo(0, 0));
        root.addView(leftScroll, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1.15f));

        // Right: driver choice.
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setPadding(dp(16), dp(12), dp(16), dp(12));
        right.setBackground(rounded(color(R.color.picker_card), dp(10)));

        TextView title = text(tr("Vulkan 驱动", "Vulkan driver"), 18, R.color.picker_text);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        right.addView(title);
        right.addView(text(tr("将在下次点击 Play 时生效。", "Applied the next time you press Play."),
                12, R.color.picker_muted), matchWrap(dp(2)));

        mDrivers = new RadioGroup(this);
        mDrivers.setOnCheckedChangeListener((group, id) -> onDriverChecked(id));
        right.addView(mDrivers, matchWrap(dp(8)));

        mDriverAdvice = text("", 12, R.color.picker_text);
        mDriverAdvice.setPadding(dp(10), dp(8), dp(10), dp(8));
        mDriverAdvice.setBackground(rounded(color(R.color.picker_bg), dp(8)));
        right.addView(mDriverAdvice, matchWrap(dp(6)));

        mDriverNote = text("", 12, R.color.picker_muted);
        right.addView(mDriverNote, matchWrap(dp(6)));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button importZip = button(tr("导入驱动 (.zip)", "Import driver (.zip)"), false);
        importZip.setOnClickListener(v -> pickDriverZip());
        actions.addView(importZip, new LinearLayout.LayoutParams(0, dp(48), 1f));
        mRemove = button(tr("移除", "Remove"), false);
        mRemove.setOnClickListener(v -> removeSelectedDriver());
        LinearLayout.LayoutParams removeParams = new LinearLayout.LayoutParams(dp(120), dp(48));
        removeParams.leftMargin = dp(10);
        actions.addView(mRemove, removeParams);
        right.addView(actions, matchWrap(dp(12)));

        right.addView(text(tr(
                "支持 AdrenoTools 驱动包（含 .so 与 meta.json 的 zip）。游戏需要 Vulkan 1.1 或更新版本及所需功能；"
                        + "若选定驱动无法启动，将自动回落到设备系统驱动。",
                "Turnip packages for AdrenoTools (a zip with a .so and meta.json) "
                        + "work here. The game needs Vulkan 1.1 or newer with the required features. If a driver cannot start, the game "
                        + "falls back to the device's own driver."), 12, R.color.picker_muted),
                matchWrap(dp(10)));

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(buildInstallCard());
        column.addView(right, matchWrap(dp(14)));
        ScrollView rightScroll = new ScrollView(this);
        mRightScroll = rightScroll;
        rightScroll.addView(column);
        LinearLayout.LayoutParams rightParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        rightParams.leftMargin = dp(20);
        root.addView(rightScroll, rightParams);
        return root;
    }

    private String versionLine() {
        String version = "?";
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            version = info.versionName;
        } catch (Exception ignored) {
        }
        // The chip model is only known from Android 12 on.
        String soc = Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : null;
        String gpu = readFirstLine(new File("/sys/class/kgsl/kgsl-3d0/gpu_model"));
        return "v" + version + "  ·  " + Build.MODEL
                + (soc != null && !soc.isEmpty() && !"unknown".equals(soc) ? "  ·  " + soc : "")
                + (gpu != null ? "  ·  " + gpu : "");
    }

    // ------------------------------------------------------------- game state

    private void refreshStatus() {
        File game = new File(mDataRoot, "LibertyRecomp/game");
        String[] installed = game.list();
        boolean installedNow = mInstallerReady
                ? (mInstallSummary != null ? mInstallSummary.gameReady : mInstalled)
                : installed != null && installed.length > 0;
        if (installedNow) {
            if (mInstallSummary != null) {
                mStatus.setText(tr(
                        "本体已就绪（TLAD: " + (mInstallSummary.tladReady ? "已装" : "未装")
                                + " · TBoGT: " + (mInstallSummary.tbogtReady ? "已装" : "未装")
                                + "），点击 Play 游玩。",
                        "Base installed (TLAD: " + (mInstallSummary.tladReady ? "yes" : "no")
                                + " · TBoGT: " + (mInstallSummary.tbogtReady ? "yes" : "no")
                                + "). Press Play."));
            } else {
                mStatus.setText(tr("游戏已安装，点击 Play 开始游玩。", "Game installed. Press Play."));
            }
        } else {
            File[] sources = new File(mDataRoot, "install").listFiles();
            boolean disc = false;
            boolean update = mBundledUpdatePath != null;
            for (File file : sources != null ? sources : new File[0]) {
                if (!file.isFile() || file.getName().startsWith(".")) continue;
                if (file.getName().toLowerCase(Locale.ROOT).endsWith(".iso")) disc = true;
                else update = true;
            }
            if (disc && update) {
                mStatus.setText(tr("已检测到游戏文件，请在右侧点击开始安装。",
                        "Game files ready. Press Install on the right."));
            } else if (mBundledUpdatePath != null) {
                mStatus.setText(tr("游戏尚未安装（TU8 已内置），请在右侧选择本体 ISO 与两个 DLC 后安装。",
                        "Not installed yet (TU8 bundled). Choose Base ISO and 2 DLCs on the right."));
            } else {
                mStatus.setText(tr("游戏尚未安装，请在右侧选择光盘镜像与 TU8 后点击安装。",
                        "Game not installed. Choose the disc image and Title Update 8 "
                                + "on the right and press Install."));
            }
        }
        String result = null;
        File report = new File(mDataRoot, "last_launch.txt");
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(report), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("result: cannot start: ")) {
                    result = line.substring("result: cannot start: ".length());
                }
            }
        } catch (IOException ignored) {
        }
        mLastLaunch.setText(result != null
                ? tr("上次启动失败：", "Last launch failed: ") + result : "");
        mLastLaunch.setVisibility(result != null ? View.VISIBLE : View.GONE);
    }

    // ---------------------------------------------------------------- crashes

    private LinearLayout mCrashCard;
    private TextView mCrashText;
    private CrashReports.Report mCrash;
    private boolean mExportingLogs;

    /** A red card that says where the last crash report was saved, with one-tap Share. */
    private View buildCrashCard() {
        mCrashCard = new LinearLayout(this);
        mCrashCard.setOrientation(LinearLayout.VERTICAL);
        mCrashCard.setPadding(dp(14), dp(10), dp(14), dp(10));
        android.graphics.drawable.GradientDrawable background = rounded(0x33FF5A5A, dp(10));
        background.setStroke(dp(2), 0xFFFF5A5A);
        mCrashCard.setBackground(background);
        TextView title = text(tr("检测到游戏异常退出 —— 已生成崩溃报告",
                "The game crashed - a crash report was saved"), 15, R.color.picker_text);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        mCrashCard.addView(title);
        mCrashText = text("", 12, R.color.picker_muted);
        mCrashCard.addView(mCrashText, matchWrap(dp(4)));
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button share = button(tr("一键分享日志包", "Share log bundle"), false);
        share.setOnClickListener(v -> shareDiagnostics());
        actions.addView(share, new LinearLayout.LayoutParams(0, dp(44), 1f));
        Button dismiss = button(tr("忽略", "Dismiss"), false);
        dismiss.setOnClickListener(v -> {
            if (mCrash != null) CrashReports.dismiss(this, mCrash);
            mCrash = null;
            mCrashCard.setVisibility(View.GONE);
        });
        LinearLayout.LayoutParams dismissParams = new LinearLayout.LayoutParams(dp(110), dp(44));
        dismissParams.leftMargin = dp(10);
        actions.addView(dismiss, dismissParams);
        mCrashCard.addView(actions, matchWrap(dp(8)));
        mCrashCard.setVisibility(View.GONE);
        return mCrashCard;
    }

    private void refreshCrash() {
        new Thread(() -> {
            CrashReports.Report report = CrashReports.collect(this, mDataRoot);
            mMain.post(() -> {
                mCrash = report;
                if (report == null) {
                    mCrashCard.setVisibility(View.GONE);
                    return;
                }
                mCrashText.setText(report.headline + tr("\n\n报告位置：Android/data/", "\n\nSaved to Android/data/")
                        + getPackageName() + "/files/crash_reports/" + report.file.getName()
                        + tr("\n可点击「一键分享日志包」打包导出崩溃信息、设备驱动与运行日志发给开发者。",
                        "\nPress Share log bundle to export the crash, device GPU, and runtime logs."));
                mCrashCard.setVisibility(View.VISIBLE);
            });
        }, "CrashReports").start();
    }

    private void shareDiagnostics() {
        if (mExportingLogs) {
            toast(tr("正在打包错误日志...", "Packing error logs..."));
            return;
        }
        mExportingLogs = true;
        toast(tr("正在打包设备信息与错误日志...", "Packing diagnostics and error logs..."));
        final String extra = buildDiagnosticNote();
        new Thread(() -> {
            try {
                CrashReports.DiagnosticBundle bundle =
                        CrashReports.exportDiagnosticsZip(this, mDataRoot, extra);
                mMain.post(() -> {
                    mExportingLogs = false;
                    launchShareBundleIntent(bundle);
                });
            } catch (Exception e) {
                Log.e(TAG, "export diagnostics failed", e);
                mMain.post(() -> {
                    mExportingLogs = false;
                    sharePlainFallback();
                });
            }
        }, "ShareLogs").start();
    }

    private String buildDiagnosticNote() {
        StringBuilder sb = new StringBuilder();
        sb.append("installed_base=").append(mInstallSummary != null && mInstallSummary.gameReady);
        if (mInstallSummary != null) {
            sb.append(" tlad=").append(mInstallSummary.tladReady)
                    .append(" tbogt=").append(mInstallSummary.tbogtReady);
            if (!mInstallSummary.gameReady && !mInstallSummary.gameReason.isEmpty()) {
                sb.append("\ninstall_reason=").append(mInstallSummary.gameReason);
            }
        }
        sb.append("\nbundled_tu8=").append(mBundledUpdatePath != null);
        return sb.toString();
    }

    private void launchShareBundleIntent(CrashReports.DiagnosticBundle bundle) {
        Uri uri = LogShareProvider.uriFor(this, bundle.zipFile);
        String text = bundle.summaryText;
        if (text.length() > 8000) text = text.substring(0, 8000) + "\n... (full logs inside .zip)";

        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("application/zip");
        send.putExtra(Intent.EXTRA_SUBJECT, "Liberty Recompiled Logs: " + Build.MODEL + " - " + bundle.headline);
        send.putExtra(Intent.EXTRA_TEXT, text);
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.setClipData(ClipData.newRawUri(bundle.zipFile.getName(), uri));
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(send, tr("一键分享错误日志包", "Share error log bundle")));
        } catch (Exception e) {
            showCopyLogDialog(text, bundle.zipFile.getAbsolutePath());
        }
    }

    private void sharePlainFallback() {
        String text = mCrash != null ? mCrash.text
                : (versionLine() + "\n" + readFilePreview(new File(mDataRoot, "last_launch.txt")));
        if (text.length() > 80000) text = text.substring(0, 80000) + "\n... (truncated)";
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, "Liberty Recompiled error log: " + Build.MODEL);
        send.putExtra(Intent.EXTRA_TEXT, text);
        try {
            startActivity(Intent.createChooser(send, tr("分享日志文本", "Share log text")));
        } catch (Exception e) {
            showCopyLogDialog(text, new File(mDataRoot, "last_launch.txt").getAbsolutePath());
        }
    }

    private void showCopyLogDialog(String summaryText, String path) {
        new AlertDialog.Builder(this)
                .setTitle(tr("未找到可用的分享应用", "No sharing app available"))
                .setMessage(tr("日志包已保存至：\n", "Log bundle saved to:\n") + path)
                .setPositiveButton(tr("复制摘要文本", "Copy summary"), (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("LibertyRecompLogs", summaryText));
                        toast(tr("已复制日志摘要到剪贴板。", "Copied log summary to clipboard."));
                    }
                })
                .setNegativeButton(tr("关闭", "Close"), null)
                .show();
    }

    private static String readFilePreview(File file) {
        if (!file.isFile()) return "";
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[16384];
            int n = in.read(buf);
            return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            return "";
        }
    }

    // ----------------------------------------------------------- installation

    private boolean mInstallerReady;
    private boolean mInstalled;
    private boolean mExpanded;
    private boolean mScanning;
    private String mBundledUpdatePath;
    private boolean mUsingBundledUpdate;
    private Installer.InstallSummary mInstallSummary;
    private final String[] mSources = new String[4];
    private final Installer.SourceCheck[] mSourceChecks = new Installer.SourceCheck[4];
    private final boolean[] mSlotInspecting = new boolean[4];
    private final TextView[] mSourceValues = new TextView[4];
    private final TextView[] mSourceInspections = new TextView[4];
    private final Button[] mChooseButtons = new Button[4];
    private final Button[] mClearButtons = new Button[4];
    private final View[] mSourceContainers = new View[4];
    private TextView mInstallTitle;
    private TextView mInstallNote;
    private TextView mStorageNote;
    private LinearLayout mInstallBody;
    private LinearLayout mSourceRows;
    private ScrollView mRightScroll;
    private Button mExpand;
    private Button mScanFolders;
    private Button mInstall;
    private Button mCancelInstall;
    private ProgressBar mProgress;
    private TextView mProgressText;
    private TextView mDriverAdvice;

    private View buildInstallCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(12), dp(16), dp(12));
        card.setBackground(rounded(color(R.color.picker_card), dp(10)));

        mInstallTitle = text(tr("游戏", "Game"), 18, R.color.picker_text);
        mInstallTitle.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(mInstallTitle);
        mInstallNote = text(tr("正在检查安装状态...", "Checking the installation..."), 12, R.color.picker_muted);
        card.addView(mInstallNote, matchWrap(dp(2)));
        mStorageNote = text("", 11, R.color.picker_muted);
        card.addView(mStorageNote, matchWrap(dp(2)));

        mExpand = button(tr("重新安装或添加资料片", "Reinstall or add episodes"), false);
        mExpand.setOnClickListener(v -> {
            mExpanded = true;
            refreshInstall();
        });
        card.addView(mExpand, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        ((LinearLayout.LayoutParams) mExpand.getLayoutParams()).topMargin = dp(10);

        mInstallBody = new LinearLayout(this);
        mInstallBody.setOrientation(LinearLayout.VERTICAL);

        mScanFolders = button(tr("一键扫描下载与 install 目录", "Auto-scan Downloads & install/"), false);
        mScanFolders.setOnClickListener(v -> scanCommonFolders());
        mInstallBody.addView(mScanFolders, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
        ((LinearLayout.LayoutParams) mScanFolders.getLayoutParams()).topMargin = dp(10);

        mSourceRows = new LinearLayout(this);
        mSourceRows.setOrientation(LinearLayout.VERTICAL);
        mInstallBody.addView(mSourceRows, matchWrap(0));
        String[] sourceLabels = sourceLabels();
        for (int i = 0; i < sourceLabels.length; ++i) {
            final int index = i;
            LinearLayout slotBox = new LinearLayout(this);
            slotBox.setOrientation(LinearLayout.VERTICAL);
            slotBox.setPadding(dp(10), dp(8), dp(10), dp(8));
            slotBox.setBackground(rounded(color(R.color.picker_bg), dp(8)));

            TextView label = text(sourceLabels[i], 13, R.color.picker_text);
            label.setTypeface(Typeface.DEFAULT_BOLD);
            slotBox.addView(label);

            mSourceValues[i] = text(tr("未选择", "Not selected"), 12, R.color.picker_muted);
            slotBox.addView(mSourceValues[i], matchWrap(dp(2)));

            mSourceInspections[i] = text("", 11, R.color.picker_muted);
            slotBox.addView(mSourceInspections[i], matchWrap(dp(2)));

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            Button choose = button(tr("选文件...", "File..."), false);
            choose.setOnClickListener(v -> chooseSource(index));
            row.addView(choose, new LinearLayout.LayoutParams(0, dp(40), 1f));
            mChooseButtons[i] = choose;

            Button folder = button(tr("选文件夹", "Folder"), false);
            folder.setOnClickListener(v -> chooseSourceFolder(index));
            LinearLayout.LayoutParams folderParams = new LinearLayout.LayoutParams(0, dp(40), 0.9f);
            folderParams.leftMargin = dp(6);
            row.addView(folder, folderParams);

            Button clear = button(tr("清除", "Clear"), false);
            clear.setOnClickListener(v -> clearSource(index));
            LinearLayout.LayoutParams clearParams = new LinearLayout.LayoutParams(dp(74), dp(40));
            clearParams.leftMargin = dp(6);
            row.addView(clear, clearParams);
            mClearButtons[i] = clear;

            slotBox.addView(row, matchWrap(dp(6)));
            mSourceContainers[i] = slotBox;
            mSourceRows.addView(slotBox, matchWrap(dp(8)));
        }

        mProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        mProgress.setMax(1000);
        mInstallBody.addView(mProgress, matchWrap(dp(14)));
        mProgressText = text("", 12, R.color.picker_muted);
        mInstallBody.addView(mProgressText, matchWrap(dp(2)));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        mInstall = button(tr("开始安装", "Install"), true);
        mInstall.setOnClickListener(v -> startInstall());
        actions.addView(mInstall, new LinearLayout.LayoutParams(0, dp(52), 1f));
        mCancelInstall = button(tr("取消", "Cancel"), false);
        mCancelInstall.setOnClickListener(v -> {
            Installer.cancel();
            mProgressText.setText(tr("正在取消...", "Cancelling..."));
        });
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(dp(120), dp(52));
        cancelParams.leftMargin = dp(10);
        actions.addView(mCancelInstall, cancelParams);
        mInstallBody.addView(actions, matchWrap(dp(12)));

        mInstallBody.addView(text(tr(
                "提示：选错 TLAD / TBoGT 时会自动识别并归位。GOD 无扩展名文件若被系统选择器隐藏，"
                        + "可用上方「一键扫描」或将头文件名改为 .bin（保留同目录 .bin.data 文件夹）。"
                        + "\n也可直接放进 Android/data/" + getPackageName() + "/files/install/。",
                "Tip: Swapped TLAD / TBoGT files are auto-detected into the right slot. If a file "
                        + "picker hides extensionless GOD files, use Auto-scan above or rename the "
                        + "44KB file to .bin next to its .bin.data folder."), 11, R.color.picker_muted),
                matchWrap(dp(10)));
        card.addView(mInstallBody, matchWrap(0));
        return card;
    }

    /** Re-reads the installation state and the install/ folder, then redraws. */
    private void refreshInstall() {
        if (!mInstallerReady) {
            mInstallTitle.setText(tr("游戏", "Game"));
            mInstallNote.setText(Installer.loadError() == null
                    ? tr("正在检查安装状态...", "Checking the installation...")
                    : tr("安装器不可用（", "The installer is unavailable (")
                    + Installer.loadError()
                    + tr("）。点击 Play 后将尝试从 install/ 目录自动安装。",
                    "). The game installs itself on Play from the install/ folder."));
            mExpand.setVisibility(View.GONE);
            mInstallBody.setVisibility(View.GONE);
            return;
        }
        if (Installer.running()) {
            showInstallProgress();
            return;
        }
        new Thread(() -> {
            Installer.InstallSummary summary = Installer.installSummary(mDataRoot);
            mMain.post(() -> {
                mInstallSummary = summary;
                mInstalled = summary.gameReady;
                preselectFromInstallFolder();
                updateInstallViews(summary.gameReady ? null : summary.gameReason);
                refreshStatus();
            });
        }, "InstallState").start();
    }

    private void updateInstallViews(String reason) {
        boolean running = Installer.running();
        mInstallTitle.setText(mInstalled ? tr("游戏已安装", "Game installed") : tr("安装游戏", "Install the game"));
        if (mInstalled && mInstallSummary != null) {
            mInstallNote.setText(tr(
                    "已安装：GTA IV 本体 ✓  ·  失落与诅咒 TLAD "
                            + (mInstallSummary.tladReady ? "✓" : "✗")
                            + "  ·  夜生活之曲 TBoGT "
                            + (mInstallSummary.tbogtReady ? "✓" : "✗")
                            + "\n如需补装或重装 DLC，可点下方按钮展开。",
                    "Installed: Base ✓ · TLAD "
                            + (mInstallSummary.tladReady ? "✓" : "✗")
                            + " · TBoGT "
                            + (mInstallSummary.tbogtReady ? "✓" : "✗")));
        } else if (mBundledUpdatePath != null) {
            mInstallNote.setText(tr(
                    "只需要准备：美版 GTA IV 本体 ISO 与两个 DLC 文件（TU8 补丁已内置于安装包）。",
                    "Only Base USA ISO + 2 DLC files needed (Title Update 8 is bundled).")
                    + (reason != null && !reason.equals("not installed")
                    && new File(Installer.installRoot(mDataRoot), "game").exists()
                    ? tr("\n当前安装状态：", "\nCurrent installation: ") + reason : ""));
        } else {
            mInstallNote.setText(tr("需要美版光盘镜像与 Title Update 8（0.0.8.5）。",
                    "You need your own USA disc image and Title Update 8 (0.0.8.5).")
                    + (reason != null && !reason.equals("not installed")
                    && new File(Installer.installRoot(mDataRoot), "game").exists()
                    ? tr("\n当前安装状态：", "\nCurrent installation: ") + reason : ""));
        }

        long freeBytes = mDataRoot != null ? mDataRoot.getUsableSpace() : 0;
        if (freeBytes > 0) {
            boolean low = !mInstalled && freeBytes < 8L * 1024 * 1024 * 1024;
            mStorageNote.setText(tr("可用存储空间：", "Free storage: ") + formatSize(freeBytes)
                    + (low ? tr("（建议保留至少 8 GB 用于解包本体）", " (recommend >= 8 GB free)") : ""));
            mStorageNote.setTextColor(low ? 0xFFFFC840 : color(R.color.picker_muted));
        }

        boolean showBody = !mInstalled || mExpanded || running;
        mExpand.setVisibility(showBody ? View.GONE : View.VISIBLE);
        mInstallBody.setVisibility(showBody ? View.VISIBLE : View.GONE);
        mScanFolders.setEnabled(!running && !mScanning);
        mScanFolders.setText(mScanning
                ? tr("正在扫描设备目录...", "Scanning folders...")
                : tr("一键扫描下载与 install 目录", "Auto-scan Downloads & install/"));

        for (int i = 0; i < mSources.length; ++i) {
            boolean hideUpdateRow = i == SOURCE_UPDATE && mUsingBundledUpdate && mBundledUpdatePath != null;
            if (hideUpdateRow) {
                mSourceValues[i].setText(tr("已内置 Title Update 8（0.0.8.5 · 无需另选）",
                        "Bundled Title Update 8 (0.0.8.5 · Ready)"));
                mSourceValues[i].setTextColor(0xFF5AE673);
                mSourceInspections[i].setText(tr("点击「更换」可改用外部 TU8 文件",
                        "Tap File... if you want an external TU8"));
                mSourceInspections[i].setTextColor(color(R.color.picker_muted));
                mChooseButtons[i].setText(tr("更换...", "Replace..."));
                mClearButtons[i].setVisibility(View.GONE);
            } else {
                mChooseButtons[i].setText(tr("选文件...", "File..."));
                mClearButtons[i].setVisibility(View.VISIBLE);
                String path = mSources[i];
                mSourceValues[i].setText(path != null ? displayPathWithSize(path) : tr("未选择", "Not selected"));
                mSourceValues[i].setTextColor(color(path != null ? R.color.picker_text : R.color.picker_muted));
                if (mSlotInspecting[i]) {
                    mSourceInspections[i].setText(tr("正在详细校验文件内容...", "Inspecting source..."));
                    mSourceInspections[i].setTextColor(0xFFFFC840);
                } else if (mSourceChecks[i] != null && path != null) {
                    Installer.SourceCheck sc = mSourceChecks[i];
                    boolean roleMatches = slotAcceptsRole(i, sc.role) && sc.supported;
                    String prefix = roleMatches ? "✓ " : "✗ ";
                    String container = sc.container.isEmpty() ? "" : ("[" + sc.container + "] ");
                    mSourceInspections[i].setText(prefix + container + sc.summary);
                    mSourceInspections[i].setTextColor(roleMatches ? 0xFF5AE673 : 0xFFFF5A5A);
                } else {
                    mSourceInspections[i].setText("");
                }
            }
        }

        boolean anyInspecting = false;
        for (boolean inspecting : mSlotInspecting) anyInspecting |= inspecting;
        boolean baseValid = mSources[SOURCE_GAME] != null && mSourceChecks[SOURCE_GAME] != null
                && mSourceChecks[SOURCE_GAME].supported
                && "base".equals(mSourceChecks[SOURCE_GAME].role);
        boolean updateValid = mSources[SOURCE_UPDATE] != null && (mUsingBundledUpdate
                || (mSourceChecks[SOURCE_UPDATE] != null && mSourceChecks[SOURCE_UPDATE].supported
                && "tu8".equals(mSourceChecks[SOURCE_UPDATE].role)));
        boolean tladValid = mSources[SOURCE_TLAD] == null || (mSourceChecks[SOURCE_TLAD] != null
                && mSourceChecks[SOURCE_TLAD].supported
                && ("tlad".equals(mSourceChecks[SOURCE_TLAD].role)
                || "dlc_both".equals(mSourceChecks[SOURCE_TLAD].role)));
        boolean tbogtValid = mSources[SOURCE_TBOGT] == null || (mSourceChecks[SOURCE_TBOGT] != null
                && mSourceChecks[SOURCE_TBOGT].supported
                && ("tbogt".equals(mSourceChecks[SOURCE_TBOGT].role)
                || "dlc_both".equals(mSourceChecks[SOURCE_TBOGT].role)));

        boolean gameReady = baseValid && updateValid && tladValid && tbogtValid;
        boolean hasDlcSelected = mSources[SOURCE_TLAD] != null || mSources[SOURCE_TBOGT] != null;
        boolean episodesOnly = mInstalled && mSources[SOURCE_GAME] == null
                && (!mUsingBundledUpdate ? mSources[SOURCE_UPDATE] == null : true)
                && hasDlcSelected && tladValid && tbogtValid;
        boolean canInstall = !running && !mScanning && !anyInspecting && (gameReady || episodesOnly);

        mInstall.setEnabled(canInstall);
        mInstall.setAlpha(canInstall ? 1f : 0.4f);
        mInstall.setText(episodesOnly ? tr("安装选中的资料片 DLC", "Install selected episodes")
                : tr("开始安装", "Install"));
        mCancelInstall.setVisibility(running ? View.VISIBLE : View.GONE);
        mScanFolders.setVisibility(running ? View.GONE : View.VISIBLE);
        mSourceRows.setVisibility(running ? View.GONE : View.VISIBLE);
        mInstall.setVisibility(running ? View.GONE : View.VISIBLE);
        mProgress.setVisibility(running ? View.VISIBLE : View.GONE);
        if (!running) mProgressText.setText("");
        mPlay.setAlpha(mInstalled && !running ? 1f : 0.5f);
    }

    private static boolean slotAcceptsRole(int slot, String role) {
        switch (slot) {
            case SOURCE_GAME:
                return "base".equals(role);
            case SOURCE_UPDATE:
                return "tu8".equals(role);
            case SOURCE_TLAD:
                return "tlad".equals(role) || "dlc_both".equals(role);
            case SOURCE_TBOGT:
                return "tbogt".equals(role) || "dlc_both".equals(role);
            default:
                return false;
        }
    }

    private static int preferredSlotForRole(String role) {
        if ("base".equals(role)) return SOURCE_GAME;
        if ("tu8".equals(role)) return SOURCE_UPDATE;
        if ("tlad".equals(role)) return SOURCE_TLAD;
        if ("tbogt".equals(role)) return SOURCE_TBOGT;
        return -1;
    }

    /** Sources found in files/install/ plus optional APK-bundled TU8 fill empty rows. */
    private void preselectFromInstallFolder() {
        if (mBundledUpdatePath != null && mSources[SOURCE_UPDATE] == null) {
            mSources[SOURCE_UPDATE] = mBundledUpdatePath;
            mUsingBundledUpdate = true;
            mSourceChecks[SOURCE_UPDATE] = new Installer.SourceCheck(
                    "tu8", "XEXP/STFS", true, new File(mBundledUpdatePath).length(),
                    tr("Title Update 8 (0.0.8.5) 已内置", "Title Update 8 (0.0.8.5) Bundled"), "");
        }
        if (mSources[SOURCE_GAME] != null) return;
        File[] files = new File(mDataRoot, "install").listFiles();
        if (files == null) return;
        for (File file : files) {
            if (file.getName().startsWith(".")) continue;
            String lower = file.getName().toLowerCase(Locale.ROOT);
            if (file.isFile() && lower.endsWith(".iso")) {
                setSource(SOURCE_GAME, file.getAbsolutePath(), false);
                break;
            }
        }
        new Thread(() -> {
            for (File file : files) {
                if (!file.isFile() || file.getName().startsWith(".")) continue;
                String p = file.getAbsolutePath();
                if (file.getName().toLowerCase(Locale.ROOT).endsWith(".iso")) continue;
                Installer.SourceCheck check = Installer.inspectAny(p);
                if (!check.supported) continue;
                mMain.post(() -> applyAutoDetectedSource(p, check));
            }
        }, "PreselectInstall").start();
    }

    private void applyAutoDetectedSource(String path, Installer.SourceCheck check) {
        if ("dlc_both".equals(check.role)) {
            if (mSources[SOURCE_TLAD] == null) {
                mSources[SOURCE_TLAD] = path;
                mSourceChecks[SOURCE_TLAD] = check;
            }
            if (mSources[SOURCE_TBOGT] == null) {
                mSources[SOURCE_TBOGT] = path;
                mSourceChecks[SOURCE_TBOGT] = check;
            }
        } else {
            int slot = preferredSlotForRole(check.role);
            if (slot < 0) return;
            if (slot == SOURCE_UPDATE && mUsingBundledUpdate && mBundledUpdatePath != null) return;
            if (mSources[slot] == null) {
                mSources[slot] = path;
                mSourceChecks[slot] = check;
                if (slot == SOURCE_UPDATE) mUsingBundledUpdate = false;
            }
        }
        updateInstallViews(null);
    }

    private void clearSource(int index) {
        mSources[index] = null;
        mSourceChecks[index] = null;
        mSlotInspecting[index] = false;
        if (index == SOURCE_UPDATE) {
            if (mBundledUpdatePath != null) {
                mSources[SOURCE_UPDATE] = mBundledUpdatePath;
                mUsingBundledUpdate = true;
                mSourceChecks[SOURCE_UPDATE] = new Installer.SourceCheck(
                        "tu8", "XEXP/STFS", true, new File(mBundledUpdatePath).length(),
                        tr("Title Update 8 (0.0.8.5) 已内置", "Title Update 8 (0.0.8.5) Bundled"), "");
            } else {
                mUsingBundledUpdate = false;
            }
        }
        updateInstallViews(null);
    }

    private void setSource(int index, String path) {
        setSource(index, path, true);
    }

    private void setSource(int index, String path, boolean allowAutoRoute) {
        if (path == null) {
            clearSource(index);
            return;
        }
        if (index == SOURCE_UPDATE) {
            mUsingBundledUpdate = path.equals(mBundledUpdatePath);
        }
        mSources[index] = path;
        mSourceChecks[index] = null;
        mSlotInspecting[index] = true;
        updateInstallViews(null);

        new Thread(() -> {
            Installer.SourceCheck check = Installer.inspectAny(path);
            mMain.post(() -> onSourceInspected(index, path, check, allowAutoRoute));
        }, "InspectSource").start();
    }

    private void onSourceInspected(int index, String path, Installer.SourceCheck check,
                                   boolean allowAutoRoute) {
        if (!path.equals(mSources[index])) return;
        mSlotInspecting[index] = false;
        mSourceChecks[index] = check;

        if ("archive".equals(check.role) || "god_chunk".equals(check.role)) {
            updateInstallViews(null);
            new AlertDialog.Builder(this)
                    .setTitle(tr("无法直接使用该文件", "Cannot use this file directly"))
                    .setMessage(check.summary + "\n\n" + path)
                    .setPositiveButton(tr("确定", "OK"), null)
                    .show();
            return;
        }

        if (allowAutoRoute && check.supported) {
            if ("dlc_both".equals(check.role)) {
                mSources[SOURCE_TLAD] = path;
                mSourceChecks[SOURCE_TLAD] = check;
                mSources[SOURCE_TBOGT] = path;
                mSourceChecks[SOURCE_TBOGT] = check;
                if (index != SOURCE_TLAD && index != SOURCE_TBOGT) {
                    clearSource(index);
                }
                toast(tr("检测到同时包含 TLAD 与 TBoGT 的合集包，已自动填入两个 DLC 槽位。",
                        "Detected both TLAD & TBoGT; assigned both DLC slots."));
                updateInstallViews(null);
                return;
            }
            int target = preferredSlotForRole(check.role);
            if (target >= 0 && target != index) {
                mSources[index] = null;
                mSourceChecks[index] = null;
                mSources[target] = path;
                mSourceChecks[target] = check;
                if (target == SOURCE_UPDATE) mUsingBundledUpdate = false;
                toast(tr("已自动识别文件类型并归位至「", "Auto-detected file role -> ")
                        + sourceLabels()[target] + tr("」", ""));
                updateInstallViews(null);
                return;
            }
        }
        updateInstallViews(null);
    }

    private boolean ensureFileAccess() {
        if (Installer.hasFileAccess(this)) return true;
        new AlertDialog.Builder(this)
                .setTitle(tr("授权文件访问", "Allow file access"))
                .setMessage(tr(
                        "为了从机身存储或 SD 卡读取游戏文件（含无扩展名 STFS/GOD 及其 .data 文件夹），"
                                + "需要授予「所有文件访问权限」。点击前往设置授权后返回。\n\n"
                                + "也可以直接把文件放进 Android/data/" + getPackageName() + "/files/install/。",
                        "To read game files and GOD folders from device storage or SD card, "
                                + "allow all files access in Settings and return.\n\n"
                                + "Or copy files into Android/data/" + getPackageName() + "/files/install/."))
                .setPositiveButton(tr("打开设置", "Open setting"), (d, w) -> Installer.requestFileAccess(this, 2))
                .setNegativeButton(tr("取消", "Cancel"), null)
                .show();
        return false;
    }

    @SuppressWarnings("deprecation")
    private void chooseSource(int index) {
        if (!ensureFileAccess()) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQUEST_SOURCE + index);
        } catch (Exception e) {
            toast(tr("当前设备没有可用的文件选择器。", "No file picker is available on this device."));
        }
    }

    @SuppressWarnings("deprecation")
    private void chooseSourceFolder(int index) {
        if (!ensureFileAccess()) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        try {
            startActivityForResult(intent, REQUEST_SOURCE_TREE + index);
        } catch (Exception e) {
            toast(tr("当前设备不支持文件夹选择器。", "Folder picker is unavailable on this device."));
        }
    }

    private void scanCommonFolders() {
        if (!ensureFileAccess() || mScanning || Installer.running()) return;
        mScanning = true;
        updateInstallViews(null);
        new Thread(() -> {
            List<File> roots = new ArrayList<>();
            roots.add(new File(mDataRoot, "install"));
            File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (dl != null) roots.add(dl);
            File ext = Environment.getExternalStorageDirectory();
            if (ext != null) {
                roots.add(new File(ext, "Downloads"));
                roots.add(new File(ext, "Documents"));
            }

            List<File> candidates = new ArrayList<>();
            for (File r : roots) {
                collectScanCandidates(r, 0, candidates);
            }

            Map<Integer, String> foundPaths = new LinkedHashMap<>();
            Map<Integer, Installer.SourceCheck> foundChecks = new LinkedHashMap<>();
            int archiveCount = 0;
            for (File f : candidates) {
                String path = f.getAbsolutePath();
                Installer.SourceCheck check = Installer.inspectAny(path);
                if ("archive".equals(check.role)) {
                    archiveCount++;
                    continue;
                }
                if (!check.supported) continue;
                if ("dlc_both".equals(check.role)) {
                    if (!foundPaths.containsKey(SOURCE_TLAD)) {
                        foundPaths.put(SOURCE_TLAD, path);
                        foundChecks.put(SOURCE_TLAD, check);
                    }
                    if (!foundPaths.containsKey(SOURCE_TBOGT)) {
                        foundPaths.put(SOURCE_TBOGT, path);
                        foundChecks.put(SOURCE_TBOGT, check);
                    }
                } else {
                    int slot = preferredSlotForRole(check.role);
                    if (slot >= 0 && !foundPaths.containsKey(slot)) {
                        foundPaths.put(slot, path);
                        foundChecks.put(slot, check);
                    }
                }
            }

            final int skippedArchives = archiveCount;
            final int checkedCount = candidates.size();
            mMain.post(() -> {
                mScanning = false;
                StringBuilder report = new StringBuilder();
                for (Map.Entry<Integer, String> e : foundPaths.entrySet()) {
                    int slot = e.getKey();
                    if (slot == SOURCE_UPDATE && mUsingBundledUpdate && mBundledUpdatePath != null) {
                        continue;
                    }
                    mSources[slot] = e.getValue();
                    mSourceChecks[slot] = foundChecks.get(slot);
                    mSlotInspecting[slot] = false;
                    if (slot == SOURCE_UPDATE) mUsingBundledUpdate = false;
                    report.append("✓ ").append(sourceLabels()[slot]).append('\n')
                            .append("   ").append(e.getValue()).append('\n');
                }
                updateInstallViews(null);
                if (report.length() == 0) {
                    String msg = tr(
                            "已扫描 " + checkedCount + " 个候选文件，未找到可安装的美版 ISO 或 DLC。",
                            "Scanned " + checkedCount + " candidates; no supported Base ISO or DLC found.");
                    if (skippedArchives > 0) {
                        msg += tr("\n\n检测到 " + skippedArchives + " 个压缩包（.zip/.7z/.rar），请先解压后再扫描或手动选择。",
                                "\n\nFound " + skippedArchives + " archive(s); extract them first.");
                    }
                    new AlertDialog.Builder(this)
                            .setTitle(tr("未检测到新文件", "No supported files found"))
                            .setMessage(msg)
                            .setPositiveButton(tr("确定", "OK"), null)
                            .show();
                } else {
                    if (skippedArchives > 0) {
                        report.append('\n').append(tr(
                                "另有 " + skippedArchives + " 个未解压压缩包被跳过。",
                                skippedArchives + " archive(s) were skipped."));
                    }
                    new AlertDialog.Builder(this)
                            .setTitle(tr("扫描完成", "Scan complete"))
                            .setMessage(report.toString().trim())
                            .setPositiveButton(tr("确定", "OK"), null)
                            .show();
                }
            });
        }, "ScanInstallDirs").start();
    }

    private static void collectScanCandidates(File dir, int depth, List<File> out) {
        if (dir == null || !dir.isDirectory() || depth > 2 || out.size() >= 180) return;
        String dirLower = dir.getName().toLowerCase(Locale.ROOT);
        if (dirLower.startsWith(".") || dirLower.endsWith(".data")) return;
        File[] items = dir.listFiles();
        if (items == null) return;
        for (File item : items) {
            if (out.size() >= 180) return;
            String name = item.getName();
            if (name.startsWith(".")) continue;
            if (item.isDirectory()) {
                if (new File(item, "default.xex").isFile()
                        || (new File(item, "setup2.xml").isFile() && new File(item, "content.dat").isFile())) {
                    out.add(item);
                } else {
                    collectScanCandidates(item, depth + 1, out);
                }
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            long len = item.length();
            boolean isGodHeader = len >= 32 * 1024 && len <= 512 * 1024
                    && new File(item.getParentFile(), name + ".data").isDirectory();
            boolean isCandidateFile = lower.endsWith(".iso") || lower.endsWith(".xexp")
                    || lower.endsWith(".zip") || lower.endsWith(".7z") || lower.endsWith(".rar")
                    || (len >= 3L * 1024 * 1024 && !lower.endsWith(".apk") && !lower.endsWith(".mp4"))
                    || isGodHeader;
            if (isCandidateFile) out.add(item);
        }
    }

    private void onSourcePicked(int index, Uri uri, boolean isTree) {
        String path = isTree ? Installer.pathFromTreeUri(uri) : Installer.pathFromUri(this, uri);
        if (path == null) {
            new AlertDialog.Builder(this)
                    .setTitle(tr("无法获取本地路径", "Cannot resolve local path"))
                    .setMessage(tr(
                            "你从「最近文件 / 微信 / QQ / 网盘」选中的条目没有暴露真实文件路径。\n\n"
                                    + "请点击左上角菜单 → 选择「手机存储 / 内部存储」→ 找到 Download 文件夹选取，"
                                    + "或者直接用上方的「一键扫描下载与 install 目录」。",
                            "This picker entry has no local filesystem path (cloud/Recents/chat app).\n\n"
                                    + "Pick from Internal Storage -> Download, or use Auto-scan above."))
                    .setPositiveButton(tr("确定", "OK"), null)
                    .show();
            return;
        }
        File target = new File(path);
        if (!target.canRead()) {
            new AlertDialog.Builder(this)
                    .setTitle(tr("无读取权限", "Cannot read source"))
                    .setMessage(tr("无法读取：\n", "Cannot read:\n") + path
                            + tr("\n\n请确认「所有文件访问权限」已开启。", "\n\nVerify all-files permission is granted."))
                    .setPositiveButton(tr("确定", "OK"), null)
                    .show();
            return;
        }
        setSource(index, path);
    }

    private void startInstall() {
        boolean episodesOnly = mSources[SOURCE_GAME] == null;
        long freeBytes = mDataRoot != null ? mDataRoot.getUsableSpace() : Long.MAX_VALUE;
        long needBytes = episodesOnly ? 2L * 1024 * 1024 * 1024 : 7L * 1024 * 1024 * 1024;
        if (freeBytes < needBytes) {
            new AlertDialog.Builder(this)
                    .setTitle(tr("可用空间不足", "Low storage space"))
                    .setMessage(tr("当前可用存储仅 ", "Available storage is ")
                            + formatSize(freeBytes)
                            + tr("，安装需要约 ", ", while installation needs about ")
                            + formatSize(needBytes)
                            + tr("。仍要继续尝试吗？", ". Continue anyway?"))
                    .setPositiveButton(tr("继续", "Continue"), (d, w) -> runInstall(episodesOnly))
                    .setNegativeButton(tr("取消", "Cancel"), null)
                    .show();
            return;
        }
        runInstall(episodesOnly);
    }

    private void runInstall(boolean episodesOnly) {
        String updateArg = episodesOnly ? null : mSources[SOURCE_UPDATE];
        if (!Installer.start(mSources[SOURCE_GAME], updateArg, mSources[SOURCE_TLAD],
                mSources[SOURCE_TBOGT], mDataRoot)) {
            toast(tr("安装任务正在进行中。", "An installation is already running."));
            return;
        }
        Log.i(TAG, "installation started" + (episodesOnly ? " (episodes only)" : ""));
        showInstallProgress();
        mRightScroll.post(() -> mRightScroll.smoothScrollTo(0, 0));
        mCancelInstall.requestFocus();
    }

    private String displayPathWithSize(String path) {
        File f = new File(path);
        String name = f.getName();
        String sizeStr = f.isFile() ? (" (" + formatSize(f.length()) + ")") : tr(" (文件夹)", " (folder)");
        return name + sizeStr + "\n" + path;
    }

    private static String formatSize(long bytes) {
        if (bytes >= 1000L * 1000 * 1000) {
            return String.format(Locale.US, "%.2f GB", bytes / 1e9);
        }
        if (bytes >= 1000L * 1000) {
            return String.format(Locale.US, "%.1f MB", bytes / 1e6);
        }
        return String.format(Locale.US, "%.0f KB", Math.max(1.0, bytes / 1024.0));
    }

    private void showInstallProgress() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        updateInstallViews(null);
        mInstallTitle.setText(tr("正在安装...", "Installing..."));
        mInstallNote.setText(tr("请保持应用在前台，完整解包通常需要数分钟。",
                "Keep the app open. This takes several minutes."));
        long[] progress = Installer.progress();
        long copied = progress[0];
        long total = progress[1];
        mProgress.setProgress(total > 0 ? (int) Math.min(1000, copied * 1000 / total) : 0);
        mProgressText.setText(total > 0
                ? String.format(Locale.ROOT, "%.1f / %.1f GB (%d%%)", copied / 1e9, total / 1e9,
                copied * 100 / total)
                : tr("正在校验源文件...", "Checking the sources..."));
        mStatus.setText(total > 0
                ? String.format(Locale.ROOT, tr("正在安装游戏... %d%%", "Installing the game... %d%%"),
                copied * 100 / total)
                : tr("正在安装游戏...", "Installing the game..."));
        if (Installer.running()) {
            mMain.postDelayed(this::showInstallProgress, 300);
            return;
        }
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        String result = Installer.takeResult();
        if (result != null && result.isEmpty()) {
            toast(tr("安装完成，点击 Play 开始游戏。", "Installation complete. Press Play."));
            Arrays.fill(mSources, null);
            Arrays.fill(mSourceChecks, null);
            Arrays.fill(mSlotInspecting, false);
            mUsingBundledUpdate = false;
            mExpanded = false;
            refreshInstall();
            mPlay.requestFocus();
        } else {
            if (result != null) {
                new AlertDialog.Builder(this)
                        .setTitle(tr("安装失败", "Installation failed"))
                        .setMessage(result)
                        .setPositiveButton(tr("确定", "OK"), null)
                        .show();
            }
            refreshInstall();
        }
    }

    // ---------------------------------------------------------------- drivers

    private File customRoot() {
        return new File(mDataRoot, "drivers");
    }

    private void refreshDrivers() {
        String current = currentDriverMode();
        mDrivers.setOnCheckedChangeListener(null);
        mDrivers.clearCheck();
        mDrivers.removeAllViews();
        mDriverModes.clear();
        addDriver(DriverBridge.TURNIP, tr("Turnip 26.3.0-R6（内置）", "Turnip 26.3.0-R6 (bundled)"),
                tr("推荐用于 Adreno 6xx/7xx", "Recommended for Adreno 6xx/7xx"));
        addDriver(DriverBridge.SYSTEM, tr("系统默认驱动", "System driver"),
                tr("使用设备自带 Vulkan 驱动，推荐用于 Adreno 8xx",
                        "Uses the device's Vulkan driver. Recommended for Adreno 8xx."));
        addDriver(DriverBridge.DIMENSITY, tr("联发科天玑（Mali / Immortalis）",
                        "MediaTek Dimensity (Mali / Immortalis)"),
                tr("使用系统 Vulkan 驱动，按 GPU 能力启用兼容路径",
                        "Uses system Vulkan with capability-based compatibility."));
        File[] packages = customRoot().listFiles();
        if (packages != null) {
            Arrays.sort(packages);
            for (File dir : packages) {
                if (!dir.isDirectory() || dir.getName().startsWith(".") || !hasLibrary(dir)) continue;
                JSONObject meta = readMeta(dir);
                String name = meta != null ? meta.optString("name", dir.getName()) : dir.getName();
                String details = meta == null ? tr("已导入驱动", "Imported driver") : join(
                        meta.optString("description"), meta.optString("driverVersion"),
                        meta.optString("author").isEmpty() ? "" : "by " + meta.optString("author"));
                addDriver(DriverBridge.CUSTOM_PREFIX + dir.getName(), name,
                        details.isEmpty() ? tr("已导入驱动", "Imported driver") : details);
            }
        }
        int index = mDriverModes.indexOf(current);
        if (index < 0) index = 0;
        if (!new File(mDataRoot, "driver.txt").isFile() && index < mDriverModes.size()) {
            writeDriverMode(mDriverModes.get(index));
        }
        mDrivers.check(index + 1);
        mDrivers.setOnCheckedChangeListener((group, id) -> onDriverChecked(id));
        updateDriverAdvice();
        updateDriverNote(index);
    }

    private static int adrenoGeneration() {
        if (!new File("/dev/kgsl-3d0").exists() && !new File("/sys/class/kgsl").exists()) {
            return 0;
        }
        String gpu = readFirstLine(new File("/sys/class/kgsl/kgsl-3d0/gpu_model"));
        if (gpu != null) {
            Matcher m = Pattern.compile("Adreno.*?([678])\\d\\d").matcher(gpu);
            if (m.find()) {
                return Integer.parseInt(m.group(1));
            }
        }
        return -1;
    }

    private void updateDriverAdvice() {
        if (mDriverAdvice == null) return;
        int gen = adrenoGeneration();
        String gpu = readFirstLine(new File("/sys/class/kgsl/kgsl-3d0/gpu_model"));
        if (gen == 0) {
            mDriverAdvice.setText(tr(
                    "非 Adreno 设备请选「系统默认驱动」。天玑设备也可选「联发科天玑」。",
                    "Use System driver on non-Adreno devices. MediaTek Dimensity also uses system Vulkan."));
        } else if (gen == 8) {
            mDriverAdvice.setText(tr(
                    "检测到高通 " + (gpu != null ? gpu : "Adreno 8xx")
                            + "：建议优先使用「系统默认驱动」，或导入 Gen8 专用 Turnip。",
                    "Adreno 8xx detected: use System driver first, or import a Gen8 Turnip zip."));
        } else if (gen == 6 || gen == 7) {
            mDriverAdvice.setText(tr(
                    "检测到高通 " + (gpu != null ? gpu : "Adreno " + gen + "xx")
                            + "：推荐优先使用「Turnip 26.3.0-R6（内置）」。",
                    "Adreno " + gen + "xx detected: bundled Turnip 26.3.0-R6 is recommended."));
        } else {
            mDriverAdvice.setText(tr(
                    "本机芯片：" + Build.MODEL
                            + "。Adreno 6xx/7xx 推荐内置 Turnip；8xx 或天玑/其他平台推荐「系统默认驱动」。",
                    "Device: " + Build.MODEL
                            + ". Adreno 6xx/7xx: Turnip R6; 8xx / Mali: System driver."));
        }
    }

    private void addDriver(String mode, String name, String details) {
        mDriverModes.add(mode);
        RadioButton button = new RadioButton(this);
        button.setId(mDriverModes.size());
        if (details.length() > 80) details = details.substring(0, 77).trim() + "...";
        android.text.SpannableStringBuilder label = new android.text.SpannableStringBuilder(name);
        label.append('\n');
        int start = label.length();
        label.append(details);
        label.setSpan(new android.text.style.RelativeSizeSpan(0.8f), start, label.length(), 0);
        label.setSpan(new android.text.style.ForegroundColorSpan(color(R.color.picker_muted)),
                start, label.length(), 0);
        button.setText(label);
        button.setTextColor(color(R.color.picker_text));
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        button.setPadding(dp(6), dp(8), dp(6), dp(8));
        button.setBackground(focusBackground(Color.TRANSPARENT));
        mDrivers.addView(button, new RadioGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void onDriverChecked(int id) {
        int index = id - 1;
        if (index < 0 || index >= mDriverModes.size()) return;
        writeDriverMode(mDriverModes.get(index));
        updateDriverNote(index);
    }

    private void updateDriverNote(int index) {
        String mode = index >= 0 && index < mDriverModes.size() ? mDriverModes.get(index) : "";
        boolean custom = mode.startsWith(DriverBridge.CUSTOM_PREFIX);
        mRemove.setEnabled(custom);
        mRemove.setAlpha(custom ? 1f : 0.4f);
        mDriverNote.setText("driver.txt: " + mode);
    }

    private String currentDriverMode() {
        String line = readFirstLine(new File(mDataRoot, "driver.txt"));
        if (line == null) {
            int gen = adrenoGeneration();
            return (gen == 0 || gen == 8) ? DriverBridge.SYSTEM : DriverBridge.TURNIP;
        }
        String lower = line.toLowerCase(Locale.ROOT);
        if (lower.equals(DriverBridge.SYSTEM)) return DriverBridge.SYSTEM;
        if (lower.equals(DriverBridge.DIMENSITY)) return DriverBridge.DIMENSITY;
        if (lower.startsWith(DriverBridge.CUSTOM_PREFIX)) {
            return DriverBridge.CUSTOM_PREFIX + line.substring(DriverBridge.CUSTOM_PREFIX.length()).trim();
        }
        return DriverBridge.TURNIP;
    }

    private void writeDriverMode(String mode) {
        try (OutputStream out = new FileOutputStream(new File(mDataRoot, "driver.txt"))) {
            out.write((mode + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.e(TAG, "writing driver.txt failed", e);
            toast("Could not save the driver choice: " + e.getMessage());
        }
    }

    private void removeSelectedDriver() {
        int index = mDrivers.getCheckedRadioButtonId() - 1;
        if (index < 0 || index >= mDriverModes.size()) return;
        String mode = mDriverModes.get(index);
        if (!mode.startsWith(DriverBridge.CUSTOM_PREFIX)) return;
        File dir = new File(customRoot(), mode.substring(DriverBridge.CUSTOM_PREFIX.length()));
        deleteRecursively(dir);
        writeDriverMode(DriverBridge.TURNIP);
        refreshDrivers();
        toast(tr("已移除驱动，切换回内置 Turnip。", "Driver removed. Using the bundled Turnip."));
    }

    @SuppressWarnings("deprecation")
    private void pickDriverZip() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {
                "application/zip", "application/x-zip-compressed", "application/octet-stream"});
        try {
            startActivityForResult(intent, REQUEST_DRIVER_ZIP);
        } catch (Exception e) {
            toast(tr("当前设备没有可用的文件选择器。", "No file picker is available on this device."));
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode >= REQUEST_SOURCE && requestCode < REQUEST_SOURCE + mSources.length) {
            if (resultCode == RESULT_OK && data != null) {
                onSourcePicked(requestCode - REQUEST_SOURCE, data.getData(), false);
            }
            return;
        }
        if (requestCode >= REQUEST_SOURCE_TREE && requestCode < REQUEST_SOURCE_TREE + mSources.length) {
            if (resultCode == RESULT_OK && data != null) {
                onSourcePicked(requestCode - REQUEST_SOURCE_TREE, data.getData(), true);
            }
            return;
        }
        if (requestCode == REQUEST_SAVE_EXPORT) {
            List<SaveManager.SaveSlotInfo> slots = mPendingSaveExportSlots;
            mPendingSaveExportSlots = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null && slots != null) {
                exportSavesToUri(data.getData(), slots);
            }
            return;
        }
        if (requestCode == REQUEST_SAVE_IMPORT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                inspectSaveImportUri(data.getData());
            }
            return;
        }
        if (requestCode == REQUEST_TOUCH_EXPORT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                exportTouchLayoutToUri(data.getData());
            }
            return;
        }
        if (requestCode == REQUEST_TOUCH_IMPORT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                importTouchLayoutFromUri(data.getData());
            }
            return;
        }
        if (requestCode == REQUEST_POST_FX_IMPORT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                importPostFx(data.getData());
            } else {
                showPostFxSettings();
            }
            return;
        }
        if (requestCode != REQUEST_DRIVER_ZIP || resultCode != RESULT_OK || data == null
                || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        setBusy(true, tr("正在导入驱动...", "Importing driver..."));
        new Thread(() -> {
            String message;
            String mode = null;
            try {
                mode = importDriver(uri);
                message = tr("驱动已导入并选中。", "Driver imported and selected.");
            } catch (IOException | RuntimeException e) {
                Log.e(TAG, "driver import failed", e);
                message = tr("导入失败：", "Import failed: ") + e.getMessage();
            }
            final String finalMessage = message;
            final String finalMode = mode;
            mMain.post(() -> {
                setBusy(false, null);
                if (finalMode != null) writeDriverMode(finalMode);
                refreshDrivers();
                toast(finalMessage);
            });
        }, "DriverImport").start();
    }

    /** Unpacks a driver zip into files/drivers/NAME/ and returns "custom:NAME". */
    private String importDriver(Uri uri) throws IOException {
        File staging = new File(customRoot(), ".import");
        deleteRecursively(staging);
        if (!staging.mkdirs()) throw new IOException("cannot create " + staging);
        long total = 0;
        List<String> libraries = new ArrayList<>();
        try (InputStream raw = getContentResolver().openInputStream(uri)) {
            if (raw == null) throw new IOException("the file could not be opened");
            try (ZipInputStream zip = new ZipInputStream(raw)) {
                ZipEntry entry;
                byte[] buffer = new byte[1 << 16];
                while ((entry = zip.getNextEntry()) != null) {
                    if (entry.isDirectory()) continue;
                    // Packages keep their files at the root or in one folder;
                    // only the file names matter.
                    String name = entry.getName().replace('\\', '/');
                    name = name.substring(name.lastIndexOf('/') + 1);
                    if (name.isEmpty() || name.startsWith(".") || name.equals("..")) continue;
                    File out = new File(staging, name);
                    try (OutputStream output = new FileOutputStream(out)) {
                        int read;
                        while ((read = zip.read(buffer)) > 0) {
                            total += read;
                            if (total > MAX_DRIVER_BYTES) throw new IOException("the zip is too large");
                            output.write(buffer, 0, read);
                        }
                    }
                    if (name.endsWith(".so")) libraries.add(name);
                }
            }
        } catch (IOException e) {
            deleteRecursively(staging);
            throw e;
        }
        if (libraries.isEmpty()) {
            deleteRecursively(staging);
            throw new IOException("no driver library (.so) in the zip");
        }
        JSONObject meta = readMeta(staging);
        String library = meta != null ? meta.optString("libraryName", "") : "";
        if (!library.isEmpty() && !new File(staging, library).isFile()) {
            deleteRecursively(staging);
            throw new IOException("meta.json names " + library + ", which is not in the zip");
        }
        if (library.isEmpty() && libraries.size() != 1) {
            deleteRecursively(staging);
            throw new IOException("several .so files and no meta.json saying which is the driver");
        }
        String base = meta != null && !meta.optString("name").isEmpty()
                ? meta.optString("name") : displayName(uri);
        String name = sanitize(base);
        File target = new File(customRoot(), name);
        deleteRecursively(target);
        if (!staging.renameTo(target)) {
            deleteRecursively(staging);
            throw new IOException("cannot move the driver into place");
        }
        Log.i(TAG, "imported driver " + name + " (" + total + " bytes)");
        return DriverBridge.CUSTOM_PREFIX + name;
    }

    private String displayName(Uri uri) {
        String name = null;
        try (Cursor cursor = getContentResolver().query(uri,
                new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) name = cursor.getString(0);
        } catch (RuntimeException ignored) {
        }
        if (name == null) name = "driver";
        if (name.toLowerCase(Locale.ROOT).endsWith(".zip")) name = name.substring(0, name.length() - 4);
        return name;
    }

    private static String sanitize(String name) {
        String clean = name.trim().replaceAll("[^A-Za-z0-9._-]+", "_").replaceAll("^[._]+", "");
        if (clean.length() > 48) clean = clean.substring(0, 48);
        return clean.isEmpty() ? "driver" : clean;
    }

    private static boolean hasLibrary(File dir) {
        String[] names = dir.list();
        if (names == null) return false;
        for (String name : names) if (name.endsWith(".so")) return true;
        return false;
    }

    private static JSONObject readMeta(File dir) {
        File meta = new File(dir, "meta.json");
        if (!meta.isFile()) return null;
        try (InputStream in = new FileInputStream(meta)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) > 0) bytes.write(buffer, 0, read);
            return new JSONObject(bytes.toString("UTF-8").replace("﻿", ""));
        } catch (Exception e) {
            return null;
        }
    }

    // -------------------------------------------------------- graphics settings

    private static final String[] RES_VALUES = {"auto", "540p", "720p", "900p", "1080p"};
    private static String[] resLabels() {
        return new String[] {
                tr("默认 / 跟随游戏内设置", "In-game / Default"),
                "540p (960x540)", "720p (1280x720)", "900p (1600x900)", "1080p (1920x1080)"};
    }

    private static final String[] UPSCALER_VALUES = {
            "auto", "native", "fsr1_quality", "fsr1_balanced", "fsr3_quality", "fsr3_balanced"};
    private static String[] upscalerLabels() {
        return new String[] {
                tr("默认 / 跟随游戏内设置", "In-game / Default"),
                tr("原生渲染（关闭超分）", "Native (Off)"),
                tr("FSR 1 · 质量", "FSR 1 · Quality"),
                tr("FSR 1 · 平衡", "FSR 1 · Balanced"),
                tr("FSR 3.1 · 质量（试验）", "FSR 3.1 · Quality (Experimental)"),
                tr("FSR 3.1 · 平衡（试验）", "FSR 3.1 · Balanced (Experimental)")};
    }

    private static final String[] AA_VALUES = {"auto", "off", "fxaa", "smaa"};
    private static String[] aaLabels() {
        return new String[] {tr("默认 / 跟随游戏内设置", "In-game / Default"),
                tr("关闭", "Off"), "FXAA", "SMAA"};
    }

    private static final String[] FPS_VALUES = {"auto", "30", "40", "60", "0"};
    private static String[] fpsLabels() {
        return new String[] {
                tr("默认 / 跟随游戏内设置", "In-game / Default"),
                tr("30 FPS（垂直同步）", "30 FPS (VSync)"),
                tr("40 FPS（垂直同步）", "40 FPS (VSync)"),
                tr("60 FPS（垂直同步）", "60 FPS (VSync)"),
                tr("不限帧率", "Unlocked")};
    }

    private static final String[] DRAW_VALUES = {"dynamic", "1.0", "0.8"};
    private static String[] drawLabels() {
        return new String[] {
                tr("动态 0.80–1.0（推荐）", "Dynamic 0.80–1.0 (Recommended)"),
                tr("固定 1.0（原版视距）", "Fixed 1.0 (Stock)"),
                tr("固定 0.8（更省负载）", "Fixed 0.8 (Lighter)")};
    }

    private static final String[] DENSITY_VALUES = {"0.4", "0.6", "1.0"};
    private static String[] densityLabels() {
        return new String[] {
                tr("低 (0.4)", "Low (0.4)"),
                tr("中 (0.6)", "Medium (0.6)"),
                tr("高 (1.0)", "High (1.0)")};
    }

    private static final String[] AUDIO_Q_VALUES = {"auto", "48", "64", "96", "128"};
    private static String[] audioQLabels() {
        return new String[] {
                tr("默认（32 块 · ~170 ms）", "Default (32 blocks · ~170 ms)"),
                tr("48 块（~256 ms · 低延迟）", "48 blocks (~256 ms · Low latency)"),
                tr("64 块（~341 ms · 均衡推荐）", "64 blocks (~341 ms · Balanced)"),
                tr("96 块（~512 ms · 高缓冲）", "96 blocks (~512 ms · Safe)"),
                tr("128 块（~683 ms · 最大缓冲）", "128 blocks (~683 ms · Max buffer)")};
    }

    private static final String[] FONT_SCALE_VALUES = {"1.0", "0.85", "1.15", "1.30"};
    private static String[] fontScaleLabels() {
        return new String[] {
                tr("标准 (100%)", "Default (100%)"),
                tr("较小 (85%)", "Small (85%)"),
                tr("较大 (115%)", "Large (115%)"),
                tr("超大 (130%)", "Extra Large (130%)")};
    }

    private static final String[] REFL_RES_VALUES = {"original", "half", "quarter"};
    private static String[] reflResLabels() {
        return new String[] {
                tr("原版（默认）", "Original (default)"),
                tr("1/2 分辨率（减负）", "Half (1/2 · lighter)"),
                tr("1/4 分辨率（省电）", "Quarter (1/4 · fastest)")};
    }

    private static final String[] COMPILE_THREADS_VALUES = {"1", "2", "3", "4"};
    private static String[] compileThreadsLabels() {
        return new String[] {
                tr("1 线程（默认）", "1 thread (default)"),
                tr("2 线程", "2 threads"),
                tr("3 线程", "3 threads"),
                tr("4 线程", "4 threads")};
    }

    private final class ArgsConfig {
        final List<String> lines = new ArrayList<>();

        ArgsConfig() {
            File argsFile = new File(mDataRoot, "args.txt");
            if (argsFile.isFile()) {
                readLines(argsFile);
            } else {
                try (InputStream in = getAssets().open("default_args.txt");
                     BufferedReader reader = new BufferedReader(
                             new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) lines.add(line);
                } catch (IOException e) {
                    Log.w(TAG, "reading default_args failed", e);
                }
            }
        }

        private void readLines(File file) {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) lines.add(line);
            } catch (IOException e) {
                Log.w(TAG, "reading args.txt failed", e);
            }
        }

        String get(String key) {
            String prefix = "--" + key + "=";
            String found = null;
            for (String raw : lines) {
                String line = raw.trim();
                if (line.startsWith(prefix)) found = line.substring(prefix.length()).trim();
            }
            return found;
        }

        void setOrRemove(String key, String value) {
            String prefix = "--" + key + "=";
            lines.removeIf(raw -> raw.trim().startsWith(prefix));
            if (value != null) lines.add(prefix + value);
        }

        boolean save() {
            if (mDataRoot == null) return false;
            File argsFile = new File(mDataRoot, "args.txt");
            File parent = argsFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) return false;
            StringBuilder out = new StringBuilder();
            for (String line : lines) out.append(line).append('\n');
            try (OutputStream stream = new FileOutputStream(argsFile, false)) {
                stream.write(out.toString().getBytes(StandardCharsets.UTF_8));
                return true;
            } catch (IOException e) {
                Log.e(TAG, "writing args.txt failed", e);
                return false;
            }
        }
    }

    private static final String[] TOUCH_LAYOUTS = {"liberty", "context", "gamepad"};
    private static final String[] TOUCH_MODES = {"auto", "on", "off"};
    private static final String[] STICK_MODES = {"auto", "fixed", "floating", "invisible"};
    private static final String[] XHYN_MOVE_MODES = {"fixed", "floating", "invisible"};
    private static final String[] XHYN_CAM_MODES = {"swipe", "stick"};
    private static final int TOUCH_LAYOUT_ID = 3800;
    private static final int TOUCH_MODE_ID = 3900;
    private static final int GYRO_MODE_ID = 4000;
    private static final int STICK_MODE_ID = 4300;
    private static final int XHYN_MOVE_ID = 4400;
    private static final int XHYN_CAM_ID = 4500;

    private File activeTouchLayoutFile() {
        return new File(new File(mDataRoot, "LibertyRecomp"), "touch-controls.ini");
    }

    private File touchLayoutSlotFile(int slot) {
        File dir = new File(new File(mDataRoot, "LibertyRecomp"), "touch_layouts");
        return new File(dir, "slot" + slot + ".ini");
    }

    private static boolean isValidTouchLayoutText(String text) {
        if (text == null) return false;
        String trimmed = text.trim();
        return trimmed.startsWith("liberty-touch 1");
    }

    private static String readUtf8File(File file) throws IOException {
        byte[] bytes = java.nio.file.Files.readAllBytes(file.toPath());
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void writeUtf8File(File file, String content) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("mkdir failed: " + parent);
        }
        try (OutputStream out = new FileOutputStream(file, false)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void exportTouchLayoutToUri(Uri uri) {
        File active = activeTouchLayoutFile();
        if (!active.isFile()) {
            toast(tr("尚未保存自定义触控布局，请先在游戏内调整或编辑后导出。",
                    "No custom touch layout saved yet. Edit or save in-game first."));
            return;
        }
        try {
            String content = readUtf8File(active);
            try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                if (out == null) throw new IOException("openOutputStream returned null");
                out.write(content.getBytes(StandardCharsets.UTF_8));
            }
            toast(tr("触控布局已导出。", "Touch layout exported."));
        } catch (IOException e) {
            Log.e(TAG, "export touch layout failed", e);
            toast(tr("导出布局失败：", "Export failed: ") + e.getMessage());
        }
    }

    private void importTouchLayoutFromUri(Uri uri) {
        try {
            StringBuilder sb = new StringBuilder();
            try (InputStream in = getContentResolver().openInputStream(uri);
                 BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                int count = 0;
                while ((line = reader.readLine()) != null && ++count <= 2048) {
                    sb.append(line).append('\n');
                }
            }
            String content = sb.toString();
            if (!isValidTouchLayoutText(content)) {
                toast(tr("无效的布局文件（缺少 liberty-touch 1 文件头）。",
                        "Invalid layout file (missing liberty-touch 1 header)."));
                return;
            }
            File active = activeTouchLayoutFile();
            if (active.isFile()) {
                writeUtf8File(new File(active.getParentFile(), "touch-controls.ini.bak"),
                        readUtf8File(active));
            }
            writeUtf8File(active, content);
            toast(tr("触控布局已导入（旧布局已备份为 touch-controls.ini.bak）。",
                    "Touch layout imported (previous layout backed up)."));
        } catch (IOException e) {
            Log.e(TAG, "import touch layout failed", e);
            toast(tr("导入布局失败：", "Import failed: ") + e.getMessage());
        }
    }

    private static int touchPercent(String raw, int min, int max) {
        if (raw == null) return 100;
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(raw)));
        } catch (NumberFormatException ignored) {
            return 100;
        }
    }

    private android.widget.SeekBar touchSlider(LinearLayout panel, ArgsConfig cfg,
                                               String key, String name, int min, int max) {
        TextView label = text("", 14, R.color.picker_text);
        panel.addView(label, matchWrap(dp(6)));
        android.widget.SeekBar bar = new android.widget.SeekBar(this);
        bar.setMin(min);
        bar.setMax(max);
        bar.setProgress(touchPercent(cfg.get(key), min, max));
        bar.setContentDescription(name);
        bar.setMinimumHeight(dp(44));
        bar.setKeyProgressIncrement(5);
        label.setText(name + "   " + bar.getProgress() + "%");
        bar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar view, int progress, boolean user) {
                label.setText(name + "   " + progress + "%");
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar view) {}
            @Override public void onStopTrackingTouch(android.widget.SeekBar view) {}
        });
        panel.addView(bar, matchWrap(0));
        return bar;
    }

    private void showTouchSettings() {
        ArgsConfig cfg = new ArgsConfig();
        ScrollView scroll = new ScrollView(this);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(20), dp(4), dp(20), dp(8));
        scroll.addView(panel);

        LinearLayout columns = new LinearLayout(this);
        boolean wide = getResources().getConfiguration().screenWidthDp >= 600;
        columns.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        panel.addView(columns, matchWrap(0));
        LinearLayout layouts = new LinearLayout(this);
        LinearLayout modes = new LinearLayout(this);
        for (LinearLayout column : new LinearLayout[]{layouts, modes}) {
            column.setOrientation(LinearLayout.VERTICAL);
            columns.addView(column, wide ? new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f) : matchWrap(0));
        }
        RadioGroup layout = optionChoice(layouts, tr("按键布局", "Touch layout"), TOUCH_LAYOUTS,
                new String[]{tr("XHYN 触控（默认）", "XHYN Mobile (default)"),
                        tr("智能触控（本项目）", "Mobile (context)"),
                        tr("Xbox 手柄", "Xbox")},
                cfg.get("gta4_touch_layout"), TOUCH_LAYOUT_ID);
        RadioGroup mode = optionChoice(modes, tr("触屏按键显示", "Show controls"), TOUCH_MODES,
                new String[]{tr("自动（连接手柄时隐藏）", "Auto (hide with gamepad)"),
                        tr("始终显示", "Always"), tr("隐藏", "Never")},
                cfg.get("touch_controls"), TOUCH_MODE_ID);
        for (RadioGroup group : new RadioGroup[]{layout, mode}) {
            for (int i = 0; i < group.getChildCount(); i++) {
                group.getChildAt(i).setMinimumHeight(dp(48));
            }
        }

        TextView help = text("", 13, R.color.picker_muted);
        panel.addView(help, matchWrap(dp(8)));
        android.widget.CheckBox autoCenter = styledCheck(
                tr("自动回正视角", "Auto-center camera"),
                tr("步行和驾驶时自动把视角转回默认方向。下次启动游戏时生效。",
                        "Returns the camera toward its default angle while walking and driving. Applies on next launch."),
                "true".equals(cfg.get("gta4_camera_auto_center")));
        panel.addView(autoCenter, matchWrap(dp(4)));
        LinearLayout tuning = new LinearLayout(this);
        tuning.setOrientation(LinearLayout.VERTICAL);
        panel.addView(tuning, matchWrap(dp(6)));
        android.widget.CheckBox arrows = styledCheck(
                tr("汽车使用左右转向键", "Use steering buttons in cars"),
                tr("轻点微调，长按打满。左右键之间、油门和刹车之间都可以滑动切换。关闭后使用摇杆。",
                        "Tap to nudge, hold for full lock. Slide between arrows or pedals. Turn off for stick steering."),
                "true".equals(cfg.get("gta4_touch_steering_buttons")));
        tuning.addView(arrows, matchWrap(dp(4)));
        android.widget.CheckBox symbols = styledCheck(
                tr("动作按键使用图标（45+ 动作）", "Use vector action icons (45+ actions)"),
                tr("步行、战斗、驾驶、飞行与手机常用动作显示矢量图标，编辑器保持文字。",
                        "Vector icons for on-foot, combat, driving, flight and phone actions; text in editor."),
                "true".equals(cfg.get("gta4_touch_symbols")));
        tuning.addView(symbols, matchWrap(dp(4)));
        android.widget.CheckBox aimLock = styledCheck(
                tr("长按锁定瞄准（0.45 秒）", "Long-press aim lock (0.45s)"),
                tr("按住瞄准键约 0.45 秒后松手保持瞄准，再次轻点解锁（上车/开手机自动解除）。",
                        "Hold Aim for ~0.45s to keep aiming hands-free; tap again to unlock."),
                "true".equals(cfg.get("gta4_touch_aim_lock")));
        tuning.addView(aimLock, matchWrap(dp(4)));
        RadioGroup stickMode = optionChoice(tuning, tr("移动摇杆模式", "Movement stick mode"),
                STICK_MODES,
                new String[]{tr("跟随局内布局（默认）", "Follow in-game setting (default)"),
                        tr("固定摇杆", "Fixed stick"),
                        tr("浮动摇杆", "Floating stick"),
                        tr("隐形摇杆（不按隐藏）", "Invisible stick (hidden until touched)")},
                cfg.get("gta4_touch_stick_mode") != null ? cfg.get("gta4_touch_stick_mode") : "auto",
                STICK_MODE_ID);
        android.widget.CheckBox normalize = styledCheck(
                tr("统一滑动灵敏度", "Scale swipes to screen height"),
                tr("按屏幕高度换算滑动距离。关闭可恢复旧版按像素计算。", "Turn off for the previous pixel-based response."),
                !"false".equals(cfg.get("gta4_touch_normalize")));
        tuning.addView(normalize, matchWrap(dp(4)));
        android.widget.CheckBox smooth = styledCheck(
                tr("步行摇杆平滑", "Smooth walking stick"),
                tr("缓和方向突变，松手立即回中。", "Soften changes of direction and stop immediately on release."),
                !"0".equals(cfg.get("gta4_touch_walk_ms")));
        tuning.addView(smooth, matchWrap(dp(4)));
        tuning.addView(text(tr("100% 为基础速度。汽车转向影响方向控制，载具镜头影响滑动视角。",
                "100% keeps the original response. Car steering and vehicle camera speed are independent."),
                13, R.color.picker_muted), matchWrap(dp(10)));
        String[] keys = {"gta4_touch_look_pct", "gta4_touch_aim_pct", "gta4_touch_vehicle_pct",
                "gta4_touch_flight_pct", "gta4_touch_steer_pct"};
        String[] titles = {tr("步行镜头", "On-foot camera"), tr("瞄准镜头", "Aiming"),
                tr("载具镜头", "Vehicle camera"), tr("飞行与跳伞镜头", "Flight and parachute camera"),
                tr("汽车转向", "Car steering")};
        android.widget.SeekBar[] bars = new android.widget.SeekBar[keys.length];
        for (int i = 0; i < keys.length; ++i) {
            boolean steering = keys[i].equals("gta4_touch_steer_pct");
            bars[i] = touchSlider(tuning, cfg, keys[i], titles[i], steering ? 25 : 10, steering ? 200 : 300);
        }
        String[] gyroModes = {"off", "aim", "always"};
        RadioGroup gyro = optionChoice(tuning, tr("陀螺仪辅助", "Gyroscope"), gyroModes,
                new String[]{tr("关闭", "Off"), tr("仅瞄准时", "When aiming"),
                        tr("始终开启", "Always during gameplay")}, cfg.get("android_touch_gyro"), GYRO_MODE_ID);
        android.widget.SeekBar gyroGain = touchSlider(tuning, cfg, "android_touch_gyro_pct",
                tr("陀螺仪灵敏度", "Gyroscope sensitivity"), 10, 300);
        android.hardware.SensorManager sensors = getSystemService(android.hardware.SensorManager.class);
        if (sensors == null || sensors.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE) == null) {
            gyro.check(GYRO_MODE_ID);
            for (int i = 1; i < gyro.getChildCount(); ++i) gyro.getChildAt(i).setEnabled(false);
            tuning.addView(text(tr("未检测到陀螺仪", "No gyroscope detected"), 13, R.color.picker_muted));
        }
        gyroGain.setEnabled(gyro.getCheckedRadioButtonId() != GYRO_MODE_ID);
        gyro.setOnCheckedChangeListener((group, id) -> gyroGain.setEnabled(id != GYRO_MODE_ID));
        Button reset = button(tr("恢复默认灵敏度", "Reset sensitivity"), false);
        reset.setOnClickListener(v -> {
            for (android.widget.SeekBar bar : bars) bar.setProgress(100);
            gyroGain.setProgress(100);
        });
        tuning.addView(reset, matchWrap(dp(4)));

        TextView profileTitle = text(tr("自定义布局方案与导入/导出", "Layout Profiles & Import / Export"),
                14, R.color.picker_text);
        profileTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tuning.addView(profileTitle, matchWrap(dp(12)));
        tuning.addView(text(tr("可将当前 touch-controls.ini 存为 3 套独立方案随时切换，或导出/导入分享。",
                "Save your current touch-controls.ini into 3 independent slots, or export/import .ini files."),
                12, R.color.picker_muted), matchWrap(dp(2)));
        for (int s = 1; s <= 3; ++s) {
            final int slot = s;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView status = text("", 13, R.color.picker_text);
            Runnable refreshSlot = () -> status.setText(tr("方案 " + slot, "Slot " + slot)
                    + (touchLayoutSlotFile(slot).isFile()
                       ? tr("（已保存）", " (saved)") : tr("（空）", " (empty)")));
            refreshSlot.run();
            row.addView(status, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            Button saveSlot = button(tr("保存", "Save"), false);
            Button loadSlot = button(tr("载入", "Load"), false);
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(dp(74), dp(38));
            bp.leftMargin = dp(6);
            row.addView(saveSlot, bp);
            row.addView(loadSlot, bp);
            saveSlot.setOnClickListener(v -> {
                File active = activeTouchLayoutFile();
                if (!active.isFile()) {
                    toast(tr("尚无已保存布局，请先在游戏内点击「触控→保存」。",
                            "No active layout file yet. Save in-game Touch settings first."));
                    return;
                }
                try {
                    writeUtf8File(touchLayoutSlotFile(slot), readUtf8File(active));
                    refreshSlot.run();
                    toast(tr("已保存到方案 " + slot + "。", "Saved to Slot " + slot + "."));
                } catch (IOException e) {
                    toast(tr("保存方案失败：", "Save slot failed: ") + e.getMessage());
                }
            });
            loadSlot.setOnClickListener(v -> {
                File src = touchLayoutSlotFile(slot);
                if (!src.isFile()) {
                    toast(tr("方案 " + slot + " 为空。", "Slot " + slot + " is empty."));
                    return;
                }
                try {
                    String content = readUtf8File(src);
                    if (!isValidTouchLayoutText(content)) {
                        toast(tr("方案文件已损坏。", "Slot file is invalid."));
                        return;
                    }
                    writeUtf8File(activeTouchLayoutFile(), content);
                    toast(tr("已载入方案 " + slot + "，下次启动游戏生效。",
                            "Loaded Slot " + slot + " for the next game launch."));
                } catch (IOException e) {
                    toast(tr("载入方案失败：", "Load slot failed: ") + e.getMessage());
                }
            });
            tuning.addView(row, matchWrap(dp(6)));
        }
        LinearLayout ioRow = new LinearLayout(this);
        ioRow.setOrientation(LinearLayout.HORIZONTAL);
        Button exportLayout = button(tr("导出布局 (.ini)", "Export (.ini)"), false);
        Button importLayout = button(tr("导入布局 (.ini)", "Import (.ini)"), false);
        LinearLayout.LayoutParams ioLp = new LinearLayout.LayoutParams(0, dp(42), 1f);
        LinearLayout.LayoutParams ioLp2 = new LinearLayout.LayoutParams(0, dp(42), 1f);
        ioLp2.leftMargin = dp(8);
        ioRow.addView(exportLayout, ioLp);
        ioRow.addView(importLayout, ioLp2);
        exportLayout.setOnClickListener(v -> {
            if (!activeTouchLayoutFile().isFile()) {
                toast(tr("尚无已保存布局，请先在游戏内点击「触控→保存」。",
                        "No active layout file yet. Save in-game Touch settings first."));
                return;
            }
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("text/plain");
            intent.putExtra(Intent.EXTRA_TITLE, "liberty-touch-layout.ini");
            startActivityForResult(intent, REQUEST_TOUCH_EXPORT);
        });
        importLayout.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQUEST_TOUCH_IMPORT);
        });
        tuning.addView(ioRow, matchWrap(dp(8)));
        LinearLayout xhynTuning = new LinearLayout(this);
        xhynTuning.setOrientation(LinearLayout.VERTICAL);
        panel.addView(xhynTuning, matchWrap(dp(6)));
        Button openTouchEditor = button(tr("自由拖拽自定义按键布局（全屏预览）",
                "Customize touch layout (drag & drop preview)"), true);
        xhynTuning.addView(openTouchEditor, matchWrap(dp(6)));
        RadioGroup xhynMove = optionChoice(xhynTuning, tr("XHYN 移动摇杆模式", "XHYN movement stick"),
                XHYN_MOVE_MODES,
                new String[]{tr("固定（默认）", "Fixed (default)"),
                        tr("浮动", "Floating"),
                        tr("隐形", "Invisible")},
                cfg.get("gta4_touch_move_mode") != null ? cfg.get("gta4_touch_move_mode") : "fixed",
                XHYN_MOVE_ID);
        RadioGroup xhynCam = optionChoice(xhynTuning, tr("XHYN 视角控制方式", "XHYN camera mode"),
                XHYN_CAM_MODES,
                new String[]{tr("划屏转视角（默认）", "Swipe screen (default)"),
                        tr("右侧摇杆", "Right stick")},
                cfg.get("gta4_touch_camera") != null ? cfg.get("gta4_touch_camera") : "swipe",
                XHYN_CAM_ID);
        android.widget.CheckBox xhynAimHold = styledCheck(
                tr("长按瞄准锁定（0.4 秒）", "Long-hold aim lock (0.4s)"),
                tr("XHYN 原版瞄准锁定：长按瞄准键 0.4 秒松手保持瞄准，再次轻点解锁。",
                        "XHYN aim hold lock: hold Aim 0.4s to latch, tap again to unlock."),
                !"false".equals(cfg.get("gta4_touch_aim_hold_lock")));
        xhynTuning.addView(xhynAimHold, matchWrap(dp(4)));
        android.widget.CheckBox xhynHints = styledCheck(
                tr("显示 Xbox 按键角标（A/B/X/Y/LT/RT）", "Show Xbox button hints"),
                tr("在图标旁显示对应手柄键名。", "Show Xbox button names beside icons."),
                !"false".equals(cfg.get("gta4_touch_button_hints")));
        xhynTuning.addView(xhynHints, matchWrap(dp(4)));
        android.widget.CheckBox xhynOutline = styledCheck(
                tr("显示按键圆形外框", "Show button circle outlines"),
                tr("为图标按键绘制圆形外框。", "Draw circular outline rings around buttons."),
                !"false".equals(cfg.get("gta4_touch_icon_outline")));
        xhynTuning.addView(xhynOutline, matchWrap(dp(4)));
        android.widget.SeekBar xhynScale = touchSlider(xhynTuning, cfg, "gta4_touch_gamepad_scale_pct",
                tr("按键整体缩放（%）", "Overall button scale (%)"), 65, 150);
        if (cfg.get("gta4_touch_gamepad_scale") != null) {
            try {
                int sp = (int) Math.round(Double.parseDouble(cfg.get("gta4_touch_gamepad_scale")) * 100.0);
                xhynScale.setProgress(Math.max(65, Math.min(150, sp)));
            } catch (NumberFormatException ignored) {}
        }
        android.widget.SeekBar xhynSwipe = touchSlider(xhynTuning, cfg, "gta4_touch_swipe_sensitivity_pct",
                tr("划屏镜头灵敏度", "Swipe camera sensitivity"), 20, 300);
        if (cfg.get("gta4_touch_swipe_sensitivity") != null) {
            try {
                int p = (int) Math.round(Double.parseDouble(cfg.get("gta4_touch_swipe_sensitivity")) * 100.0);
                xhynSwipe.setProgress(Math.max(20, Math.min(300, p)));
            } catch (NumberFormatException ignored) {}
        }
        openTouchEditor.setOnClickListener(v -> {
            ArgsConfig pre = new ArgsConfig();
            pre.setOrRemove("gta4_touch_layout", "liberty");
            pre.setOrRemove("touch_controls", checkedChoice(mode, TOUCH_MODES, TOUCH_MODE_ID));
            pre.setOrRemove("gta4_touch_move_mode", checkedChoice(xhynMove, XHYN_MOVE_MODES, XHYN_MOVE_ID));
            pre.setOrRemove("gta4_touch_camera", checkedChoice(xhynCam, XHYN_CAM_MODES, XHYN_CAM_ID));
            pre.setOrRemove("gta4_touch_aim_hold_lock", Boolean.toString(xhynAimHold.isChecked()));
            pre.setOrRemove("gta4_touch_button_hints", Boolean.toString(xhynHints.isChecked()));
            pre.setOrRemove("gta4_touch_icon_outline", Boolean.toString(xhynOutline.isChecked()));
            pre.setOrRemove("gta4_touch_gamepad_scale",
                    String.format(Locale.US, "%.2f", xhynScale.getProgress() / 100.0));
            pre.setOrRemove("gta4_touch_swipe_sensitivity",
                    String.format(Locale.US, "%.2f", xhynSwipe.getProgress() / 100.0));
            pre.save();
            refreshSettingsSummary();
            Intent editorIntent = new Intent(this, TouchEditorActivity.class);
            editorIntent.putExtra(TouchEditorActivity.EXTRA_CONTEXT, 0);
            startActivity(editorIntent);
        });

        Runnable updateHelp = () -> {
            String curLayout = checkedChoice(layout, TOUCH_LAYOUTS, TOUCH_LAYOUT_ID);
            boolean mobile = "context".equals(curLayout);
            boolean xhyn = "liberty".equals(curLayout);
            tuning.setVisibility(mobile ? View.VISIBLE : View.GONE);
            xhynTuning.setVisibility(xhyn ? View.VISIBLE : View.GONE);
            if ("off".equals(checkedChoice(mode, TOUCH_MODES, TOUCH_MODE_ID))) {
                help.setText(tr("触屏按键将隐藏。使用触屏游玩时，请选择自动或始终显示。",
                        "Controls will be hidden. Select Auto or Always to play by touch."));
            } else if (xhyn) {
                help.setText(tr("直接采用 XHYN IV-recomp 的 Liberty 触控引擎：按步行/驾车/摩托/直升机/手机/菜单自动切换，长按左上角暂停键 1.5 秒打开局内自由拖动与缩放编辑器。",
                        "Direct XHYN IV-recomp Liberty touch overlay: switches per context. Hold Pause for 1.5s in-game to drag, resize, hide and save buttons."));
            } else if (mobile) {
                help.setText(tr("左侧控制移动，滑动空白处转视角。按住奔跑、瞄准或开火也能滑动转视角。点小地图暂停。下滑可调灵敏度。",
                        "Move on the left. Swipe empty space or drag Run, Aim or Fire to look around. "
                        + "Tap the minimap to pause. Scroll for sensitivity."));
            } else {
                help.setText(tr("保留双摇杆、方向键和 Xbox 按键。想减少屏幕上的按键，可以试试智能触控或 XHYN 触控。",
                        "Two sticks, a D-pad and Xbox buttons. Try Mobile or XHYN Mobile for context-sensitive actions."));
            }
        };
        layout.setOnCheckedChangeListener((group, id) -> updateHelp.run());
        mode.setOnCheckedChangeListener((group, id) -> updateHelp.run());
        updateHelp.run();

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setView(scroll)
                .setNegativeButton(tr("取消", "Cancel"), null)
                .setPositiveButton(tr("保存", "Save"), null)
                .show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            ArgsConfig latest = new ArgsConfig();
            latest.setOrRemove("gta4_touch_layout", checkedChoice(layout, TOUCH_LAYOUTS, TOUCH_LAYOUT_ID));
            latest.setOrRemove("touch_controls", checkedChoice(mode, TOUCH_MODES, TOUCH_MODE_ID));
            latest.setOrRemove("gta4_camera_auto_center", Boolean.toString(autoCenter.isChecked()));
            if ("context".equals(checkedChoice(layout, TOUCH_LAYOUTS, TOUCH_LAYOUT_ID))) {
                latest.setOrRemove("gta4_touch_steering_buttons", Boolean.toString(arrows.isChecked()));
                latest.setOrRemove("gta4_touch_symbols", Boolean.toString(symbols.isChecked()));
                latest.setOrRemove("gta4_touch_aim_lock", aimLock.isChecked() ? "true" : null);
                String smVal = checkedChoice(stickMode, STICK_MODES, STICK_MODE_ID);
                latest.setOrRemove("gta4_touch_stick_mode", "auto".equals(smVal) ? null : smVal);
                latest.setOrRemove("gta4_touch_normalize", Boolean.toString(normalize.isChecked()));
                latest.setOrRemove("gta4_touch_walk_ms", smooth.isChecked() ? "35" : "0");
                latest.setOrRemove("android_touch_gyro", checkedChoice(gyro, gyroModes, GYRO_MODE_ID));
                latest.setOrRemove("android_touch_gyro_pct", Integer.toString(gyroGain.getProgress()));
                for (int i = 0; i < keys.length; ++i) {
                    latest.setOrRemove(keys[i], Integer.toString(bars[i].getProgress()));
                }
            }
            if ("liberty".equals(checkedChoice(layout, TOUCH_LAYOUTS, TOUCH_LAYOUT_ID))) {
                latest.setOrRemove("gta4_touch_move_mode", checkedChoice(xhynMove, XHYN_MOVE_MODES, XHYN_MOVE_ID));
                latest.setOrRemove("gta4_touch_camera", checkedChoice(xhynCam, XHYN_CAM_MODES, XHYN_CAM_ID));
                latest.setOrRemove("gta4_touch_aim_hold_lock", Boolean.toString(xhynAimHold.isChecked()));
                latest.setOrRemove("gta4_touch_button_hints", Boolean.toString(xhynHints.isChecked()));
                latest.setOrRemove("gta4_touch_icon_outline", Boolean.toString(xhynOutline.isChecked()));
                latest.setOrRemove("gta4_touch_gamepad_scale",
                        String.format(Locale.US, "%.2f", xhynScale.getProgress() / 100.0));
                latest.setOrRemove("gta4_touch_swipe_sensitivity",
                        String.format(Locale.US, "%.2f", xhynSwipe.getProgress() / 100.0));
            }
            if (!latest.save()) {
                toast(tr("保存 args.txt 失败。", "Failed to save args.txt."));
                return;
            }
            refreshSettingsSummary();
            dialog.dismiss();
            toast(tr("按键设置已保存，下次启动游戏生效。", "Touch settings saved for the next game launch."));
        });
        dialog.getWindow().setLayout(Math.min(dp(600),
                (int) (getResources().getDisplayMetrics().widthPixels * 0.92f)),
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private void refreshSettingsSummary() {
        if (mGraphicsSummary == null || mDataRoot == null) return;
        ArgsConfig cfg = new ArgsConfig();
        String rawLayout = cfg.get("gta4_touch_layout");
        String layout = "gamepad".equals(rawLayout) ? "Xbox"
                : ("context".equals(rawLayout) ? tr("智能触控", "Mobile") : tr("XHYN 触控", "XHYN"));
        mTouchLayout.setText(tr("操控选项 · ", "Control options · ") + layout
                + ("off".equals(cfg.get("touch_controls")) ? tr("（隐藏）", " (hidden)") : ""));
        String res = cfg.get("resolution");
        String upscaler = readUpscalerChoice(cfg);
        String fps = cfg.get("gta4_frame_limit");
        String aa = cfg.get("gta4_native_anti_aliasing");
        String audioQ = cfg.get("audio_maxqframes");
        String zhFullRaw = cfg.get("zh_full");
        boolean zhFullOn = !"true".equals(cfg.get("zh_menu_preview"))
                && (zhFullRaw != null ? "true".equals(zhFullRaw) : (isZh() && hasZhFullAsset()));
        mGraphicsSummary.setText(join(
                res != null ? res : tr("默认分辨率", "Default res"),
                formatUpscalerShort(upscaler),
                fps != null ? ("0".equals(fps) ? tr("不限帧率", "Unlocked") : fps + " FPS")
                        : tr("默认帧率", "Default FPS"),
                aa != null ? "AA: " + aa.toUpperCase(Locale.ROOT) : null,
                audioQ != null ? tr("音频队列 ", "AudioQ ") + audioQ : null,
                zhFullOn ? tr("中文全量", "ZH Full") : null,
                "true".equals(cfg.get("android_phone_vibration")) ? tr("手机震动", "Phone Vib") : null,
                getPreferences(MODE_PRIVATE).getBoolean(LibertyActivity.EXTRA_TRAINER, false)
                        ? tr("修改器", "Trainer") : null));
    }

    private static String readUpscalerChoice(ArgsConfig cfg) {
        String up = cfg.get("gta4_native_upscaler");
        if (up == null) return "auto";
        if ("native".equals(up) || "none".equals(up)) return "native";
        if ("fsr1".equals(up)) {
            return "balanced".equals(cfg.get("gta4_fsr1_quality"))
                    ? "fsr1_balanced" : "fsr1_quality";
        }
        if ("fsr3".equals(up)) {
            return "balanced".equals(cfg.get("gta4_temporal_upscaler_quality"))
                    ? "fsr3_balanced" : "fsr3_quality";
        }
        return "auto";
    }

    private static String formatUpscalerShort(String choice) {
        switch (choice) {
            case "native": return "Native";
            case "fsr1_quality": return "FSR1 Q";
            case "fsr1_balanced": return "FSR1 B";
            case "fsr3_quality": return "FSR3 Q";
            case "fsr3_balanced": return "FSR3 B";
            default: return "Default upscaler";
        }
    }

    private void showPostFxSettings() {
        PostFxSettings.show(this, isZh(), () -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQUEST_POST_FX_IMPORT);
        });
    }

    private void importPostFx(Uri uri) {
        new Thread(() -> {
            try {
                String name = PostFxSettings.importFilter(getApplicationContext(), uri);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    toast(tr("已导入 ", "Imported ") + name);
                    showPostFxSettings();
                });
            } catch (Exception error) {
                Log.w(TAG, "FX import failed", error);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    new AlertDialog.Builder(this)
                            .setTitle(tr("FX 导入失败", "FX import failed"))
                            .setMessage(error.getMessage())
                            .setPositiveButton(android.R.string.ok, (dialog, which) -> showPostFxSettings())
                            .show();
                });
            }
        }, "PostFxImport").start();
    }

    private void showGraphicsSettings() {
        ArgsConfig cfg = new ArgsConfig();
        android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(14), dp(18), dp(14));
        card.setBackground(rounded(color(R.color.picker_card), dp(10)));

        TextView title = text(tr("画面与运行设置", "Graphics & tuning settings"), 18, R.color.picker_text);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(title);
        card.addView(text(tr("读写 files/args.txt，点击保存后在下次启动游戏生效。",
                "Reads & saves files/args.txt. Applied on next Play."), 12,
                R.color.picker_muted), matchWrap(dp(2)));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);

        Button postFx = button(tr("FX 滤镜", "FX filters"), false);
        postFx.setOnClickListener(v -> showPostFxSettings());
        panel.addView(postFx, matchWrap(dp(10)));

        TextView presetHeading = text(tr("快捷预设", "Quick presets"), 15, R.color.picker_text);
        presetHeading.setTypeface(Typeface.DEFAULT_BOLD);
        panel.addView(presetHeading, matchWrap(dp(10)));
        LinearLayout presets = new LinearLayout(this);
        presets.setOrientation(LinearLayout.HORIZONTAL);
        Button preset8s = button("8s Gen 4 · 900p", false);
        Button preset720 = button("720p · FSR1", false);
        Button presetDefault = button(tr("默认", "Default"), false);
        LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(0, dp(40), 1f);
        LinearLayout.LayoutParams p2 = new LinearLayout.LayoutParams(0, dp(40), 1f);
        p2.leftMargin = dp(8);
        LinearLayout.LayoutParams p3 = new LinearLayout.LayoutParams(0, dp(40), 0.8f);
        p3.leftMargin = dp(8);
        presets.addView(preset8s, p1);
        presets.addView(preset720, p2);
        presets.addView(presetDefault, p3);
        panel.addView(presets, matchWrap(dp(6)));
        Button presetMali = button(tr("天玑 / Mali · 540p 兼容预设", "Dimensity / Mali · 540p preset"),
                false);
        panel.addView(presetMali, matchWrap(dp(6)));

        boolean zhMenuChecked = "true".equals(cfg.get("zh_menu_preview"));
        android.widget.CheckBox zhMenu = styledCheck("中文菜单试验",
                "仅替换本体的「游戏」「新游戏」和「开始」。使用原版游戏文件，下次启动生效。",
                zhMenuChecked);
        try (InputStream pack = getAssets().open("Resources/zh_menu.bin")) {
            panel.addView(zhMenu, matchWrap(dp(8)));
        } catch (IOException absent) {
            zhMenu.setChecked(false);
        }

        // Full Chinese pack: menus, subtitles, key-based translation. Uses the
        // original USA RPF/XEX; enabled by default on Chinese system locales.
        String zhFullRaw = cfg.get("zh_full");
        boolean zhFullChecked = zhFullRaw != null ? "true".equals(zhFullRaw) : (!zhMenuChecked && isZh());
        android.widget.CheckBox zhFull = styledCheck("中文全量（试验）",
                "菜单与字幕全量汉化，按原汉化组译文与字形显示；中文系统默认开启，下次启动生效。",
                zhFullChecked);
        if (hasZhFullAsset()) {
            panel.addView(zhFull, matchWrap(dp(8)));
        } else {
            zhFull.setChecked(false);
        }
        String zhOverlayRaw = cfg.get("gta4_zh_native_overlay");
        boolean zhOverlayChecked = zhOverlayRaw == null || "true".equals(zhOverlayRaw);
        android.widget.CheckBox zhOverlay = styledCheck(
                tr("原生分辨率渲染中文（路线 1）", "Native-resolution Chinese overlay"),
                tr("在屏幕原生分辨率单独合成未压缩中文字模与高清数字，避免 540p/720p 下发虚；可关闭对比。",
                        "Renders unshrunk Chinese glyphs and crisp ASCII at physical display resolution above 540p/720p game frames."),
                zhOverlayChecked);
        if (hasZhFullAsset() && hasZhOverlayAsset()) {
            panel.addView(zhOverlay, matchWrap(dp(4)));
        } else {
            zhOverlay.setChecked(false);
        }
        String subtitlesRaw = cfg.get("gta4_default_subtitles");
        boolean defaultSubtitlesChecked = subtitlesRaw != null ? "true".equals(subtitlesRaw) : isZh();
        android.widget.CheckBox defaultSubtitles = styledCheck(
                tr("中文系统默认开启游戏字幕", "Default subtitles ON for Chinese"),
                tr("若存档中未单独保存过字幕开关，进入游戏时自动开启对话字幕。",
                        "Turns on dialogue subtitles by default when no subtitle preference is saved in profile."),
                defaultSubtitlesChecked);
        panel.addView(defaultSubtitles, matchWrap(dp(4)));
        zhMenu.setOnCheckedChangeListener((b, on) -> { if (on) zhFull.setChecked(false); });
        zhFull.setOnCheckedChangeListener((b, on) -> { if (on) zhMenu.setChecked(false); });

        android.widget.CheckBox trainer = styledCheck(
                tr("启用内置修改器（单机）", "Enable built-in trainer (single-player)"),
                tr("默认关闭，不修改存档；联机时自动禁用。启用后游戏左上角显示可拖动悬浮按钮，下次启动生效。",
                        "Off by default; never edits saves; auto-disabled online. Shows a draggable top-left overlay button on next launch."),
                getPreferences(MODE_PRIVATE).getBoolean(LibertyActivity.EXTRA_TRAINER, false));
        panel.addView(trainer, matchWrap(dp(8)));

        android.widget.CheckBox quickResume = styledCheck(
                tr("快速恢复（单机试验）", "Quick Resume (single-player experiment)"),
                tr("下次启动生效。切到后台时尝试暂停，回到游戏时继续。系统回收进程后需读档，请正常保存进度。",
                        "Applies on next launch. Tries to pause in the background and resume on return. Save regularly in case Android ends the process."),
                getPreferences(MODE_PRIVATE).getBoolean(LibertyActivity.EXTRA_QUICK_RESUME, false));
        panel.addView(quickResume, matchWrap(dp(8)));

        String curRes = cfg.get("resolution");
        RadioGroup resGroup = optionChoice(panel, tr("分辨率", "Resolution"), RES_VALUES, resLabels(),
                curRes != null ? curRes : "auto", 3000);
        RadioGroup upscalerGroup = optionChoice(panel, tr("超分辨率 / 缩放", "Upscaler"),
                UPSCALER_VALUES, upscalerLabels(), readUpscalerChoice(cfg), 3100);
        String curAa = cfg.get("gta4_native_anti_aliasing");
        RadioGroup aaGroup = optionChoice(panel, tr("抗锯齿", "Anti-Aliasing"), AA_VALUES, aaLabels(),
                curAa != null ? curAa : "auto", 3200);
        String curFps = cfg.get("gta4_frame_limit");
        RadioGroup fpsGroup = optionChoice(panel, tr("帧率上限", "Frame Rate Limit"),
                FPS_VALUES, fpsLabels(), curFps != null ? curFps : "auto", 3300);

        String curDraw = "true".equals(cfg.get("gta4_dynamic_draw_distance"))
                ? "dynamic" : ("0.8".equals(cfg.get("gta4_draw_distance_scale")) ? "0.8" : "1.0");
        RadioGroup drawGroup = optionChoice(panel, tr("绘制视距", "Draw Distance"),
                DRAW_VALUES, drawLabels(), curDraw, 3400);
        String curDensity = cfg.get("gta4_traffic_density_scale");
        RadioGroup densityGroup = optionChoice(panel, tr("车辆与行人密度", "Traffic & Pedestrian Density"),
                DENSITY_VALUES, densityLabels(), curDensity != null ? curDensity : "0.4", 3500);
        String curRefl = cfg.get("gta4_reflection_resolution");
        RadioGroup reflGroup = optionChoice(panel, tr("反射分辨率", "Reflection Resolution"),
                REFL_RES_VALUES, reflResLabels(), curRefl != null ? curRefl : "original", 4100);
        String curCompileThreads = cfg.get("gta4_native_pipeline_compile_threads");
        RadioGroup compileThreadsGroup = optionChoice(panel,
                tr("后台管线编译线程", "Background Pipeline Compile Threads"),
                COMPILE_THREADS_VALUES, compileThreadsLabels(),
                curCompileThreads != null ? curCompileThreads : "1", 4200);
        android.widget.CheckBox prewarm = styledCheck(
                tr("启动时预热常用着色器（实验）", "Preload frequent shaders at startup (experimental)"),
                tr("根据之前游玩记录预热，可能延长启动时间。首次运行没有记录时跳过。",
                        "Uses previous runs and can increase startup time. Skipped without a cache."),
                "true".equals(cfg.get("gta4_native_startup_prewarm")));
        panel.addView(prewarm, matchWrap(dp(4)));
        android.widget.CheckBox pipelineLookahead = styledCheck(
                tr("帧内管线预准备（测试）", "In-frame pipeline lookahead (test)"),
                tr("在帧录制开始时提前准备接下来会用到的管线。默认关闭，开启后可对比街景卡顿。",
                        "Prepares upcoming graphics pipelines at the start of frame recording. Off by default."),
                "true".equalsIgnoreCase(cfg.get("gta4_native_pipeline_lookahead")));
        panel.addView(pipelineLookahead, matchWrap(dp(4)));
        android.widget.CheckBox diskCache = styledCheck(
                tr("缓存已解码的纹理（实验）", "Cache decoded textures (experimental)"),
                tr("最多约 256 MB。仅用于部分 CPU 解码纹理。存储较慢时建议关闭。",
                        "Up to 256 MB for selected CPU-decoded textures. Leave off on slow storage."),
                "true".equals(cfg.get("gta4_native_converted_texture_disk_cache")));
        panel.addView(diskCache, matchWrap(dp(4)));
        String curAudioQ = cfg.get("audio_maxqframes");
        RadioGroup audioQGroup = optionChoice(panel, tr("音频缓冲队列深度（音画延迟）",
                "Audio Queue Depth (Latency)"), AUDIO_Q_VALUES, audioQLabels(),
                curAudioQ != null ? curAudioQ : "auto", 3600);
        android.widget.CheckBox adaptiveAudio = styledCheck(
                tr("自适应音频恢复", "Adaptive audio recovery"),
                tr("断音后短暂等待缓冲，减少连续杂音。默认开启，可关闭做听感对照。",
                        "Briefly rebuilds the audio queue after a dropout. On by default."),
                !"false".equalsIgnoreCase(cfg.get("audio_adaptive_rebuffer")));
        panel.addView(adaptiveAudio, matchWrap(dp(4)));
        android.widget.CheckBox audioLittleCores = styledCheck(
                tr("音频处理放到小核（试验）", "Run audio processing on little cores (experimental)"),
                tr("将游戏音频混音和 XMA 解码线程限制在可用的小核。重启游戏生效。",
                        "Runs the game mixer and XMA decoder on available little cores. Applies on next launch."),
                "true".equalsIgnoreCase(cfg.get("audio_use_little_cores")));
        panel.addView(audioLittleCores, matchWrap(dp(4)));
        String curFontScale = cfg.get("gta4_zh_font_scale");
        RadioGroup fontScaleGroup = optionChoice(panel, tr("中文与字幕字体大小",
                "Chinese & Subtitle Font Size"), FONT_SCALE_VALUES, fontScaleLabels(),
                curFontScale != null ? curFontScale : "1.0", 3700);

        TextView vibHeading = text(tr("手柄与震动", "Controller & Vibration"), 15, R.color.picker_text);
        vibHeading.setTypeface(Typeface.DEFAULT_BOLD);
        panel.addView(vibHeading, matchWrap(dp(12)));

        android.widget.CheckBox controllerVibCheck = styledCheck(
                tr("手柄双震动马达", "Controller dual-motor vibration"),
                tr("启用蓝牙手柄左右双马达震动反馈（SDL Haptic 与 Android VibratorManager）。",
                        "Enables dual-motor controller rumble via SDL Haptic & Android VibratorManager."),
                !"false".equals(cfg.get("input_controller_vibration")));
        panel.addView(controllerVibCheck, matchWrap(dp(4)));

        android.widget.CheckBox phoneVibCheck = styledCheck(
                tr("手机震动", "Phone vibration"),
                tr("游戏触发震动反馈时同步震动手机本体（默认关闭，触屏游玩时可手动开启）。",
                        "Uses phone vibrator on game rumble events (OFF by default; useful for touch play)."),
                "true".equals(cfg.get("android_phone_vibration")));
        panel.addView(phoneVibCheck, matchWrap(dp(2)));

        boolean osdOn = !"false".equals(cfg.get("osd"));
        android.widget.CheckBox osdCheck = styledCheck(
                tr("显示顶部性能状态栏 (OSD)", "Show Top Performance OSD"),
                tr("在屏幕中上方单排显示 FPS、CPU、内存、功耗、电量与音频队列（无需 Root）。",
                        "Top-center single-row overlay: FPS, CPU, RAM, power, battery and audio queue."),
                osdOn);
        panel.addView(osdCheck, matchWrap(dp(10)));

        android.widget.CheckBox osdFpsCheck = styledCheck(
                tr("OSD：FPS、帧时间与 Draw Calls", "OSD: FPS & Frame Time"),
                tr("通过引擎内置计数器实时显示帧率与帧耗时（无需 Root）。",
                        "Engine frame rate and frame time counters (no Root required)."),
                !"false".equals(cfg.get("osd_fps")));
        panel.addView(osdFpsCheck, matchWrap(dp(2)));

        android.widget.CheckBox osdCpuRamCheck = styledCheck(
                tr("OSD：CPU 与内存占用", "OSD: CPU & RAM"),
                tr("显示进程 CPU 百分比与常驻内存大小。",
                        "Process CPU load and resident memory usage."),
                !"false".equals(cfg.get("osd_cpu")) && !"false".equals(cfg.get("osd_ram")));
        panel.addView(osdCpuRamCheck, matchWrap(dp(2)));

        android.widget.CheckBox osdPowerBatCheck = styledCheck(
                tr("OSD：功耗、电池电量与温度", "OSD: Power, Battery % & Temp"),
                tr("显示当前估算功耗 (mW)、剩余电量百分比与电池温度。",
                        "Estimated power draw (mW), battery percentage and temperature."),
                !"false".equals(cfg.get("osd_power")) || !"false".equals(cfg.get("osd_battery")));
        panel.addView(osdPowerBatCheck, matchWrap(dp(2)));

        android.widget.CheckBox osdAudioCheck = styledCheck(
                tr("OSD：音频队列与延迟", "OSD: Audio Queue & Latency"),
                tr("显示游戏音频缓冲块数与当前音频延迟。",
                        "Audio buffer depth and latency."),
                !"false".equals(cfg.get("osd_audio")));
        panel.addView(osdAudioCheck, matchWrap(dp(2)));

        android.widget.CheckBox osdRootGpuCheck = styledCheck(
                tr("OSD：GPU 占用率（需 Root 接口）", "OSD: GPU Load (Root only)"),
                tr("尝试读取 /sys/class/kgsl GPU 占用；未 Root 设备将自动静默跳过。",
                        "Reads /sys/class/kgsl GPU busy via su; skipped automatically if unrooted."),
                "true".equals(cfg.get("osd_root_gpu")));
        panel.addView(osdRootGpuCheck, matchWrap(dp(2)));

        boolean thermalOn = "true".equals(cfg.get("android_thermal_guard"))
                || "true".equals(cfg.get("android_perf_hint"));
        android.widget.CheckBox thermalCheck = styledCheck(
                tr("性能提示与温控保护 (ADPF)", "Perf Hint & Thermal Guard"),
                tr("启用 Android ADPF 性能提示与过热自动降视距保护。",
                        "Enables ADPF performance hints and automatic thermal throttling protection."),
                thermalOn);
        panel.addView(thermalCheck, matchWrap(dp(6)));

        boolean verboseLog = "info".equals(cfg.get("log_level"));
        android.widget.CheckBox verboseCheck = styledCheck(
                tr("详细诊断日志 (info)", "Verbose info logging"),
                tr("向 logcat 输出详细诊断信息（日常游玩建议关闭以减少开销）。",
                        "Detailed diagnostic logs in logcat (uncheck for lower overhead during play)."),
                verboseLog);
        panel.addView(verboseCheck, matchWrap(dp(4)));
        android.widget.CheckBox hitchLog = styledCheck(
                tr("卡顿诊断记录（最近 16 次）", "Hitch diagnostics log (recent 16)"),
                tr("帧间隔超过 50 ms 时记录各阶段耗时，并在退出时汇总最近 16 次卡顿。",
                        "Logs stage breakdown when frame interval exceeds 50 ms and summarizes the last 16 hitches."),
                "true".equals(cfg.get("gta4_native_hitch_log")));
        panel.addView(hitchLog, matchWrap(dp(4)));

        preset8s.setOnClickListener(v -> {
            selectOption(resGroup, RES_VALUES, "900p", 3000);
            selectOption(upscalerGroup, UPSCALER_VALUES, "native", 3100);
            selectOption(aaGroup, AA_VALUES, "off", 3200);
            selectOption(fpsGroup, FPS_VALUES, "30", 3300);
            selectOption(drawGroup, DRAW_VALUES, "dynamic", 3400);
            selectOption(densityGroup, DENSITY_VALUES, "0.6", 3500);
            selectOption(audioQGroup, AUDIO_Q_VALUES, "64", 3600);
            osdCheck.setChecked(true);
            thermalCheck.setChecked(true);
            verboseCheck.setChecked(false);
        });
        preset720.setOnClickListener(v -> {
            selectOption(resGroup, RES_VALUES, "720p", 3000);
            selectOption(upscalerGroup, UPSCALER_VALUES, "fsr1_quality", 3100);
            selectOption(aaGroup, AA_VALUES, "off", 3200);
            selectOption(fpsGroup, FPS_VALUES, "30", 3300);
            selectOption(drawGroup, DRAW_VALUES, "dynamic", 3400);
            selectOption(densityGroup, DENSITY_VALUES, "0.4", 3500);
            selectOption(audioQGroup, AUDIO_Q_VALUES, "64", 3600);
            osdCheck.setChecked(true);
            thermalCheck.setChecked(true);
            verboseCheck.setChecked(false);
        });
        presetMali.setOnClickListener(v -> {
            selectOption(resGroup, RES_VALUES, "540p", 3000);
            selectOption(upscalerGroup, UPSCALER_VALUES, "native", 3100);
            selectOption(aaGroup, AA_VALUES, "off", 3200);
            selectOption(fpsGroup, FPS_VALUES, "30", 3300);
            selectOption(drawGroup, DRAW_VALUES, "dynamic", 3400);
            selectOption(densityGroup, DENSITY_VALUES, "0.4", 3500);
            selectOption(reflGroup, REFL_RES_VALUES, "quarter", 4100);
            selectOption(compileThreadsGroup, COMPILE_THREADS_VALUES, "1", 4200);
            selectOption(audioQGroup, AUDIO_Q_VALUES, "48", 3600);
            adaptiveAudio.setChecked(true);
            thermalCheck.setChecked(true);
            verboseCheck.setChecked(false);
        });
        presetDefault.setOnClickListener(v -> {
            selectOption(resGroup, RES_VALUES, "auto", 3000);
            selectOption(upscalerGroup, UPSCALER_VALUES, "auto", 3100);
            selectOption(aaGroup, AA_VALUES, "auto", 3200);
            selectOption(fpsGroup, FPS_VALUES, "auto", 3300);
            selectOption(drawGroup, DRAW_VALUES, "dynamic", 3400);
            selectOption(densityGroup, DENSITY_VALUES, "0.4", 3500);
            selectOption(reflGroup, REFL_RES_VALUES, "original", 4100);
            selectOption(compileThreadsGroup, COMPILE_THREADS_VALUES, "1", 4200);
            prewarm.setChecked(false);
            pipelineLookahead.setChecked(false);
            diskCache.setChecked(false);
            selectOption(audioQGroup, AUDIO_Q_VALUES, "auto", 3600);
            adaptiveAudio.setChecked(true);
            osdCheck.setChecked(true);
            thermalCheck.setChecked(false);
            verboseCheck.setChecked(false);
            hitchLog.setChecked(false);
        });

        ScrollView scroll = new ScrollView(this);
        scroll.addView(panel);
        card.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.END);
        Button cancel = button(tr("取消", "Cancel"), false);
        Button save = button(tr("保存", "Save"), true);
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(dp(120), dp(44));
        LinearLayout.LayoutParams saveParams = new LinearLayout.LayoutParams(dp(120), dp(44));
        saveParams.leftMargin = dp(10);
        buttons.addView(cancel, cancelParams);
        buttons.addView(save, saveParams);
        card.addView(buttons, matchWrap(dp(12)));

        cancel.setOnClickListener(v -> dialog.dismiss());
        save.setOnClickListener(v -> {
            String resVal = checkedChoice(resGroup, RES_VALUES, 3000);
            if (!cfg.lines.contains(LibertyActivity.LAUNCHER_SETTINGS_MARKER))
                cfg.lines.add(LibertyActivity.LAUNCHER_SETTINGS_MARKER);
            cfg.setOrRemove("resolution", "auto".equals(resVal) ? null : resVal);

            String upVal = checkedChoice(upscalerGroup, UPSCALER_VALUES, 3100);
            if ("auto".equals(upVal)) {
                cfg.setOrRemove("gta4_native_upscaler", null);
                cfg.setOrRemove("gta4_fsr1_quality", null);
                cfg.setOrRemove("gta4_temporal_upscaler_quality", null);
            } else if ("native".equals(upVal)) {
                cfg.setOrRemove("gta4_native_upscaler", "native");
                cfg.setOrRemove("gta4_fsr1_quality", null);
                cfg.setOrRemove("gta4_temporal_upscaler_quality", null);
            } else if (upVal.startsWith("fsr1_")) {
                cfg.setOrRemove("gta4_native_upscaler", "fsr1");
                cfg.setOrRemove("gta4_fsr1_quality", upVal.substring("fsr1_".length()));
                cfg.setOrRemove("gta4_temporal_upscaler_quality", null);
            } else if (upVal.startsWith("fsr3_")) {
                cfg.setOrRemove("gta4_native_upscaler", "fsr3");
                cfg.setOrRemove("gta4_temporal_upscaler_quality", upVal.substring("fsr3_".length()));
                cfg.setOrRemove("gta4_fsr1_quality", null);
            }

            String aaVal = checkedChoice(aaGroup, AA_VALUES, 3200);
            if ("auto".equals(aaVal)) {
                cfg.setOrRemove("gta4_native_anti_aliasing", null);
                cfg.setOrRemove("gta4_native_anti_aliasing_unified", null);
            } else {
                cfg.setOrRemove("gta4_native_anti_aliasing", aaVal);
                cfg.setOrRemove("gta4_native_anti_aliasing_unified", "true");
            }

            String fpsVal = checkedChoice(fpsGroup, FPS_VALUES, 3300);
            if ("auto".equals(fpsVal)) {
                cfg.setOrRemove("gta4_frame_limit", null);
                cfg.setOrRemove("gta4_present_mode", null);
            } else {
                cfg.setOrRemove("gta4_frame_limit", fpsVal);
                cfg.setOrRemove("gta4_present_mode", "0".equals(fpsVal) ? "immediate" : "vsync");
            }

            String drawVal = checkedChoice(drawGroup, DRAW_VALUES, 3400);
            if ("dynamic".equals(drawVal)) {
                cfg.setOrRemove("gta4_dynamic_draw_distance", "true");
                cfg.setOrRemove("gta4_dynamic_draw_distance_min", "0.80");
                cfg.setOrRemove("gta4_draw_distance_scale", null);
            } else {
                cfg.setOrRemove("gta4_dynamic_draw_distance", "false");
                cfg.setOrRemove("gta4_dynamic_draw_distance_min", null);
                cfg.setOrRemove("gta4_draw_distance_scale", drawVal);
            }

            String densVal = checkedChoice(densityGroup, DENSITY_VALUES, 3500);
            cfg.setOrRemove("gta4_traffic_density_scale", densVal);
            cfg.setOrRemove("gta4_parked_car_density_scale", densVal);
            cfg.setOrRemove("gta4_ped_density_scale", densVal);
            cfg.setOrRemove("gta4_scenario_ped_density_scale", densVal);

            String reflVal = checkedChoice(reflGroup, REFL_RES_VALUES, 4100);
            cfg.setOrRemove("gta4_reflection_resolution", "original".equals(reflVal) ? null : reflVal);
            String compileThreadsVal = checkedChoice(compileThreadsGroup, COMPILE_THREADS_VALUES, 4200);
            cfg.setOrRemove("gta4_native_pipeline_compile_threads",
                    "1".equals(compileThreadsVal) ? null : compileThreadsVal);
            cfg.setOrRemove("gta4_native_startup_prewarm", prewarm.isChecked() ? "true" : null);
            cfg.setOrRemove("gta4_native_pipeline_lookahead", pipelineLookahead.isChecked() ? "true" : null);
            cfg.setOrRemove("gta4_native_converted_texture_disk_cache", diskCache.isChecked() ? "true" : null);
            String audioQVal = checkedChoice(audioQGroup, AUDIO_Q_VALUES, 3600);
            cfg.setOrRemove("audio_maxqframes", "auto".equals(audioQVal) ? null : audioQVal);
            cfg.setOrRemove("audio_adaptive_rebuffer", adaptiveAudio.isChecked() ? null : "false");
            cfg.setOrRemove("audio_use_little_cores", audioLittleCores.isChecked() ? "true" : null);
            cfg.setOrRemove("gta4_native_hitch_log", hitchLog.isChecked() ? "true" : null);
            String fontScaleVal = checkedChoice(fontScaleGroup, FONT_SCALE_VALUES, 3700);
            cfg.setOrRemove("gta4_zh_font_scale", "1.0".equals(fontScaleVal) ? null : fontScaleVal);

            cfg.setOrRemove("osd", osdCheck.isChecked() ? null : "false");
            cfg.setOrRemove("osd_fps", osdFpsCheck.isChecked() ? null : "false");
            cfg.setOrRemove("osd_cpu", osdCpuRamCheck.isChecked() ? null : "false");
            cfg.setOrRemove("osd_ram", osdCpuRamCheck.isChecked() ? null : "false");
            cfg.setOrRemove("osd_power", osdPowerBatCheck.isChecked() ? null : "false");
            cfg.setOrRemove("osd_battery", osdPowerBatCheck.isChecked() ? null : "false");
            cfg.setOrRemove("osd_audio", osdAudioCheck.isChecked() ? null : "false");
            cfg.setOrRemove("osd_root_gpu", osdRootGpuCheck.isChecked() ? "true" : null);
            cfg.setOrRemove("zh_menu_preview", zhMenu.isChecked() ? "true" : null);
            if (zhFull.isChecked()) {
                cfg.setOrRemove("zh_full", "true");
            } else {
                cfg.setOrRemove("zh_full", isZh() ? "false" : null);
            }
            if (defaultSubtitles.isChecked()) {
                cfg.setOrRemove("gta4_default_subtitles", isZh() ? null : "true");
            } else {
                cfg.setOrRemove("gta4_default_subtitles", isZh() ? "false" : null);
            }
            if (hasZhOverlayAsset()) {
                cfg.setOrRemove("gta4_zh_native_overlay", zhOverlay.isChecked() ? null : "false");
            }
            cfg.setOrRemove("input_controller_vibration",
                    controllerVibCheck.isChecked() ? null : "false");
            cfg.setOrRemove("android_phone_vibration",
                    phoneVibCheck.isChecked() ? "true" : null);
            boolean thermal = thermalCheck.isChecked();
            cfg.setOrRemove("android_perf_hint", thermal ? "true" : "false");
            cfg.setOrRemove("android_thermal_guard", thermal ? "true" : "false");
            if (thermal) cfg.setOrRemove("android_perf_hint_target_ms", "30.0");

            boolean verbose = verboseCheck.isChecked();
            cfg.setOrRemove("log_level", verbose ? "info" : "warn");
            cfg.setOrRemove("diagnostics", "true");
            cfg.setOrRemove("diagnostics_categories",
                    verbose ? "logging,native-profiler" : "native-profiler");

            // Keep performance_test's thermal flag synchronized so play() does not override args.txt.
            perfTestPreferences().edit().remove(PERF_THERMAL_GUARD).apply();

            if (cfg.save()) {
                getPreferences(MODE_PRIVATE).edit()
                        .putBoolean(LibertyActivity.EXTRA_TRAINER, trainer.isChecked())
                        .putBoolean(LibertyActivity.EXTRA_QUICK_RESUME, quickResume.isChecked()).apply();
                refreshSettingsSummary();
                toast(tr("设置已保存至 args.txt。", "Graphics settings saved to args.txt."));
            } else {
                toast(tr("保存 args.txt 失败。", "Failed to save args.txt."));
            }
            dialog.dismiss();
        });

        dialog.setContentView(card);
        android.view.Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
            window.setLayout(Math.min(dp(600), (int) (metrics.widthPixels * 0.92f)),
                    (int) (metrics.heightPixels * 0.92f));
        }
        dialog.show();
        save.requestFocus();
    }

    private RadioGroup optionChoice(LinearLayout panel, String title, String[] values,
                                    String[] labels, String current, int idBase) {
        TextView heading = text(title, 15, R.color.picker_text);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        panel.addView(heading, matchWrap(dp(12)));
        RadioGroup group = new RadioGroup(this);
        for (int i = 0; i < values.length; ++i) {
            RadioButton choice = new RadioButton(this);
            choice.setId(idBase + i);
            choice.setText(labels[i]);
            choice.setTextColor(color(R.color.picker_text));
            choice.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            choice.setPadding(dp(6), dp(5), dp(6), dp(5));
            choice.setBackground(focusBackground(Color.TRANSPARENT));
            choice.setFocusable(true);
            group.addView(choice);
        }
        selectOption(group, values, current, idBase);
        panel.addView(group, matchWrap(dp(2)));
        return group;
    }

    private static void selectOption(RadioGroup group, String[] values, String target, int idBase) {
        int match = 0;
        for (int i = 0; i < values.length; ++i) {
            if (values[i].equals(target)) {
                match = i;
                break;
            }
        }
        group.check(idBase + match);
    }

    private static String checkedChoice(RadioGroup group, String[] values, int idBase) {
        int index = group.getCheckedRadioButtonId() - idBase;
        return index >= 0 && index < values.length ? values[index] : values[0];
    }

    private boolean hasZhFullAsset() {
        try (InputStream ignored = getAssets().open("Resources/zh_full.bin")) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private boolean hasZhOverlayAsset() {
        try (InputStream ignored = getAssets().open("Resources/zh_overlay.bin")) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // --------------------------------------------------------- save manager

    private void showSaveManager() {
        if (mDataRoot == null) {
            toast(tr("数据目录尚未准备就绪。", "Data folder is not ready yet."));
            return;
        }
        android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        mSaveManagerDialog = dialog;

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(14), dp(18), dp(14));
        card.setBackground(rounded(color(R.color.picker_card), dp(10)));

        TextView title = text(tr("存档管理（导入 / 导出）", "Save Manager (Import / Export)"), 18,
                R.color.picker_text);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(title);

        TextView desc = text(tr(
                "支持本体与 DLC（TLAD / TBoGT）存档可视化管理。仅导出存档数据、缩略图与 header，"
                        + "自动剔除账号身份、成就与个人配置；导入时会自动适配本机 XUID 并备份将被覆盖的存档。",
                "Manages Base / TLAD / TBoGT saves with thumbnails. Exports save payloads, "
                        + "thumbnails, and headers only (excludes profile identity, achievements, and config). "
                        + "Imports adapt XUID and auto-backup any overwritten slot."),
                12, R.color.picker_muted);
        card.addView(desc, matchWrap(dp(4)));

        mSaveTargetXuidView = text("", 12, R.color.picker_text);
        card.addView(mSaveTargetXuidView, matchWrap(dp(6)));

        LinearLayout topActions = new LinearLayout(this);
        topActions.setOrientation(LinearLayout.HORIZONTAL);
        mSaveExportAllBtn = button(tr("全部导出备份 (.zip)", "Export All (.zip)"), false);
        Button importBtn = button(tr("导入存档 (.zip)", "Import Save (.zip)"), true);
        LinearLayout.LayoutParams expParams = new LinearLayout.LayoutParams(0, dp(42), 1f);
        LinearLayout.LayoutParams impParams = new LinearLayout.LayoutParams(0, dp(42), 1f);
        impParams.leftMargin = dp(10);
        topActions.addView(mSaveExportAllBtn, expParams);
        topActions.addView(importBtn, impParams);
        card.addView(topActions, matchWrap(dp(10)));

        mSaveListContainer = new LinearLayout(this);
        mSaveListContainer.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(mSaveListContainer);
        card.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.END);
        Button close = button(tr("关闭", "Close"), false);
        bottom.addView(close, new LinearLayout.LayoutParams(dp(120), dp(42)));
        card.addView(bottom, matchWrap(dp(10)));

        importBtn.setOnClickListener(v -> launchSaveImportPicker());
        close.setOnClickListener(v -> dialog.dismiss());
        dialog.setOnDismissListener(d -> {
            if (mSaveManagerDialog == dialog) {
                mSaveManagerDialog = null;
                mSaveListContainer = null;
                mSaveTargetXuidView = null;
                mSaveExportAllBtn = null;
            }
        });

        dialog.setContentView(card);
        android.view.Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
            window.setLayout(Math.min(dp(640), (int) (metrics.widthPixels * 0.92f)),
                    (int) (metrics.heightPixels * 0.90f));
        }
        dialog.show();
        refreshSaveManagerList();
    }

    private void refreshSaveManagerList() {
        if (mSaveListContainer == null || mDataRoot == null) return;
        final LinearLayout listView = mSaveListContainer;
        final TextView xuidView = mSaveTargetXuidView;
        final Button exportAllBtn = mSaveExportAllBtn;

        listView.removeAllViews();
        listView.addView(text(tr("正在扫描存档...", "Scanning saves..."), 13, R.color.picker_muted),
                matchWrap(dp(12)));

        new Thread(() -> {
            List<SaveManager.SaveSlotInfo> saves = SaveManager.listSaves(mDataRoot);
            String targetXuid = SaveManager.resolveTargetXuid(mDataRoot);
            Map<String, List<SaveManager.SaveSlotInfo>> savesByProfile = new LinkedHashMap<>();
            List<android.graphics.Bitmap> thumbs = new ArrayList<>(saves.size());
            for (SaveManager.SaveSlotInfo s : saves) {
                savesByProfile.computeIfAbsent(s.xuid, xuid -> new ArrayList<>()).add(s);
                thumbs.add(s.loadThumbnail());
            }
            mMain.post(() -> {
                if (mSaveListContainer != listView) return;
                listView.removeAllViews();
                if (xuidView != null) {
                    xuidView.setText(tr("当前导入目标：", "Import target: ") + saveProfileLabel(targetXuid)
                            + (saves.isEmpty() ? ""
                            : tr("  ·  共 " + saves.size() + " 个存档",
                                 "  ·  " + saves.size() + " save(s)")));
                }
                if (exportAllBtn != null) {
                    exportAllBtn.setEnabled(!saves.isEmpty());
                    exportAllBtn.setOnClickListener(v -> exportSaveProfile(savesByProfile));
                }
                if (saves.isEmpty()) {
                    TextView empty = text(tr(
                            "尚未检测到本地存档（saves/<XUID>/545407F2/00000001/）。\n"
                                    + "你可以先启动游戏存档，或点击上方「导入存档 (.zip)」直接导入他人或旧设备备份。",
                            "No saves found under saves/<XUID>/545407F2/00000001/.\n"
                                    + "Play to create a save or tap Import Save (.zip) above."),
                            13, R.color.picker_muted);
                    empty.setPadding(dp(8), dp(14), dp(8), dp(14));
                    listView.addView(empty, matchWrap(dp(8)));
                    return;
                }
                java.text.SimpleDateFormat df = new java.text.SimpleDateFormat(
                        "yyyy-MM-dd HH:mm", Locale.getDefault());
                for (int i = 0; i < saves.size(); ++i) {
                    SaveManager.SaveSlotInfo slot = saves.get(i);
                    android.graphics.Bitmap thumb = thumbs.get(i);

                    LinearLayout row = new LinearLayout(this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(10), dp(10), dp(10), dp(10));
                    row.setBackground(rounded(0xFF21262D, dp(8)));

                    ImageView img = new ImageView(this);
                    img.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    img.setBackgroundColor(0xFF12161C);
                    if (thumb != null) {
                        img.setImageBitmap(thumb);
                    }
                    LinearLayout.LayoutParams imgParams = new LinearLayout.LayoutParams(dp(96), dp(54));
                    row.addView(img, imgParams);

                    LinearLayout infoCol = new LinearLayout(this);
                    infoCol.setOrientation(LinearLayout.VERTICAL);
                    TextView nameView = text(slot.displayName, 14, R.color.picker_text);
                    nameView.setTypeface(Typeface.DEFAULT_BOLD);
                    infoCol.addView(nameView);

                    String meta = slot.slotName + "  ·  " + slot.episodeTag
                            + "  ·  " + formatSize(slot.payloadBytes)
                            + "\n" + df.format(new java.util.Date(slot.modifiedMs))
                            + (savesByProfile.size() > 1 ? ("  ·  " + saveProfileLabel(slot.xuid)) : "")
                            + (slot.hasHeader ? "" : tr("  ·  [缺少 .header]", "  ·  [missing .header]"));
                    infoCol.addView(text(meta, 11, slot.hasHeader ? R.color.picker_muted : R.color.picker_error),
                            matchWrap(dp(2)));
                    LinearLayout.LayoutParams infoParams = new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    infoParams.leftMargin = dp(12);
                    infoParams.rightMargin = dp(10);
                    row.addView(infoCol, infoParams);

                    Button exportOne = button(tr("导出", "Export"), false);
                    exportOne.setOnClickListener(v -> launchSaveExportPicker(
                            java.util.Collections.singletonList(slot),
                            "GTA4-" + slot.slotName + "-" + saveDateStamp() + ".zip"));
                    row.addView(exportOne, new LinearLayout.LayoutParams(dp(76), dp(38)));

                    listView.addView(row, matchWrap(dp(8)));
                }
            });
        }, "SaveScan").start();
    }

    private String saveProfileLabel(String xuid) {
        return SaveManager.SHARED_XUID.equals(xuid)
                ? tr("共享存档", "Shared saves") : "XUID " + xuid;
    }

    private void exportSaveProfile(Map<String, List<SaveManager.SaveSlotInfo>> savesByProfile) {
        String filename = "GTA4-Saves-Backup-" + saveDateStamp() + ".zip";
        if (savesByProfile.size() == 1) {
            launchSaveExportPicker(savesByProfile.values().iterator().next(), filename);
        } else if (!savesByProfile.isEmpty()) {
            List<String> profiles = new ArrayList<>(savesByProfile.keySet());
            String[] labels = new String[profiles.size()];
            for (int i = 0; i < profiles.size(); i++) {
                String profile = profiles.get(i);
                labels[i] = saveProfileLabel(profile) + " · " + savesByProfile.get(profile).size();
            }
            new AlertDialog.Builder(this)
                    .setTitle(tr("选择要导出的存档账号", "Choose a save profile to export"))
                    .setItems(labels, (dialog, index) -> launchSaveExportPicker(
                            savesByProfile.get(profiles.get(index)), filename))
                    .setNegativeButton(tr("取消", "Cancel"), null)
                    .show();
        }
    }

    private static String saveDateStamp() {
        return new java.text.SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new java.util.Date());
    }

    @SuppressWarnings("deprecation")
    private void launchSaveExportPicker(List<SaveManager.SaveSlotInfo> slots, String suggestedName) {
        if (slots == null || slots.isEmpty()) return;
        mPendingSaveExportSlots = slots;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        intent.putExtra(Intent.EXTRA_TITLE, suggestedName);
        try {
            startActivityForResult(intent, REQUEST_SAVE_EXPORT);
        } catch (Exception e) {
            mPendingSaveExportSlots = null;
            toast(tr("当前设备没有可用的文件保存器。", "No document creator is available on this device."));
        }
    }

    @SuppressWarnings("deprecation")
    private void launchSaveImportPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {
                "application/zip", "application/x-zip-compressed", "application/octet-stream"});
        try {
            startActivityForResult(intent, REQUEST_SAVE_IMPORT);
        } catch (Exception e) {
            toast(tr("当前设备没有可用的文件选择器。", "No file picker is available on this device."));
        }
    }

    private String appVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {
            return "";
        }
    }

    private void exportSavesToUri(Uri uri, List<SaveManager.SaveSlotInfo> slots) {
        setBusy(true, tr("正在打包导出存档...", "Exporting save backup..."));
        new Thread(() -> {
            String err = null;
            try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                if (out == null) throw new IOException("cannot open output stream");
                SaveManager.exportToZip(slots, out, appVersionName());
            } catch (IOException | RuntimeException e) {
                Log.e(TAG, "save export failed", e);
                err = e.getMessage();
            }
            final String finalErr = err;
            mMain.post(() -> {
                setBusy(false, null);
                if (finalErr == null) {
                    toast(tr("已导出 " + slots.size() + " 个存档（已自动剔除账号身份与配置）。",
                            "Exported " + slots.size() + " save(s) without profile identity or config."));
                } else {
                    toast(tr("导出失败：", "Export failed: ") + finalErr);
                }
            });
        }, "SaveExport").start();
    }

    private void inspectSaveImportUri(Uri uri) {
        setBusy(true, tr("正在校验存档压缩包...", "Validating save archive..."));
        new Thread(() -> {
            SaveManager.ImportPlan plan = null;
            String err = null;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IOException("cannot open archive");
                plan = SaveManager.inspectImportZip(in);
            } catch (IOException | RuntimeException e) {
                Log.e(TAG, "save inspect failed", e);
                err = e.getMessage();
            }
            final SaveManager.ImportPlan finalPlan = plan;
            final String finalErr = err;
            mMain.post(() -> {
                setBusy(false, null);
                if (finalPlan != null) {
                    showImportPlanDialog(finalPlan);
                } else {
                    new AlertDialog.Builder(this)
                            .setTitle(tr("存档校验失败", "Invalid save archive"))
                            .setMessage(tr("无法导入该文件：\n", "Cannot import this archive:\n")
                                    + (finalErr != null ? finalErr : "unknown error")
                                    + tr("\n\n请选择 LibertyRecomp 的 GTA IV Xbox 360 存档 ZIP。",
                                         "\n\nChoose a LibertyRecomp GTA IV Xbox 360 save ZIP."))
                            .setPositiveButton(tr("确定", "OK"), null)
                            .show();
                }
            });
        }, "SaveInspect").start();
    }

    private void showImportPlanDialog(SaveManager.ImportPlan plan) {
        String targetXuid = SaveManager.resolveTargetXuid(mDataRoot);
        List<SaveManager.SaveSlotInfo> currentSaves = SaveManager.listSaves(mDataRoot);
        Map<String, SaveManager.SaveSlotInfo> occupied = new LinkedHashMap<>();
        for (SaveManager.SaveSlotInfo cur : currentSaves) {
            if (cur.xuid.equals(targetXuid)) {
                occupied.put(cur.slotName, cur);
            }
        }

        android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(14), dp(18), dp(14));
        card.setBackground(rounded(color(R.color.picker_card), dp(10)));

        TextView title = text(tr("确认导入存档", "Confirm Save Import"), 18, R.color.picker_text);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(title);

        card.addView(text(tr(
                "已检查 " + plan.slots.size() + " 个存档，将导入到" + saveProfileLabel(targetXuid) + "。",
                "Validated " + plan.slots.size() + " save(s). Importing to " + saveProfileLabel(targetXuid) + "."),
                12, R.color.picker_muted), matchWrap(dp(4)));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);

        final RadioGroup targetSlotGroup;
        final String[] targetSlotValues;

        if (plan.slots.size() == 1) {
            SaveManager.ArchiveSlot only = plan.slots.get(0);
            LinearLayout preview = new LinearLayout(this);
            preview.setOrientation(LinearLayout.HORIZONTAL);
            preview.setGravity(Gravity.CENTER_VERTICAL);
            preview.setPadding(dp(10), dp(10), dp(10), dp(10));
            preview.setBackground(rounded(0xFF21262D, dp(8)));

            ImageView img = new ImageView(this);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setBackgroundColor(0xFF12161C);
            android.graphics.Bitmap bmp = only.decodeThumbnail();
            if (bmp != null) img.setImageBitmap(bmp);
            preview.addView(img, new LinearLayout.LayoutParams(dp(96), dp(54)));

            LinearLayout metaCol = new LinearLayout(this);
            metaCol.setOrientation(LinearLayout.VERTICAL);
            TextView dname = text(only.header.displayName.isEmpty()
                    ? only.slotName : only.header.displayName, 14, R.color.picker_text);
            dname.setTypeface(Typeface.DEFAULT_BOLD);
            metaCol.addView(dname);
            metaCol.addView(text(only.slotName + " · " + only.episodeTag + " · "
                    + formatSize(only.payloadBytes.length), 12, R.color.picker_muted), matchWrap(dp(2)));
            LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            mp.leftMargin = dp(12);
            preview.addView(metaCol, mp);
            content.addView(preview, matchWrap(dp(8)));

            List<String> choiceLabels = SaveManager.buildTargetSlotChoices(
                    mDataRoot, targetXuid, only.slotName, isZh());
            targetSlotValues = new String[choiceLabels.size()];
            for (int i = 0; i < choiceLabels.size(); ++i) {
                targetSlotValues[i] = SaveManager.extractSlotFromChoiceLabel(choiceLabels.get(i));
            }
            targetSlotGroup = optionChoice(
                    content,
                    tr("选择导入到的目标槽位", "Select target save slot"),
                    targetSlotValues,
                    choiceLabels.toArray(new String[0]),
                    only.slotName,
                    5000);

            TextView warnView = text("", 12, R.color.picker_error);
            Runnable updateWarn = () -> {
                String chosen = checkedChoice(targetSlotGroup, targetSlotValues, 5000);
                if (occupied.containsKey(chosen)) {
                    warnView.setText(tr(
                            "注意：目标槽位 " + chosen + " 已有存档，导入前将自动备份到 LibertyRecomp/save_backups/。",
                            "Note: " + chosen + " is occupied and will be auto-backed up before overwrite."));
                    warnView.setVisibility(View.VISIBLE);
                } else {
                    warnView.setVisibility(View.GONE);
                }
            };
            targetSlotGroup.setOnCheckedChangeListener((g, id) -> updateWarn.run());
            updateWarn.run();
            content.addView(warnView, matchWrap(dp(6)));
        } else {
            targetSlotGroup = null;
            targetSlotValues = null;
            int overwriteCount = 0;
            for (SaveManager.ArchiveSlot slot : plan.slots) {
                if (occupied.containsKey(slot.slotName)) overwriteCount++;
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(8), dp(8), dp(8), dp(8));
                row.setBackground(rounded(0xFF21262D, dp(8)));

                ImageView img = new ImageView(this);
                img.setScaleType(ImageView.ScaleType.CENTER_CROP);
                img.setBackgroundColor(0xFF12161C);
                android.graphics.Bitmap bmp = slot.decodeThumbnail();
                if (bmp != null) img.setImageBitmap(bmp);
                row.addView(img, new LinearLayout.LayoutParams(dp(72), dp(42)));

                String label = (slot.header.displayName.isEmpty() ? slot.slotName : slot.header.displayName)
                        + "\n" + slot.slotName + " · " + slot.episodeTag
                        + (occupied.containsKey(slot.slotName)
                           ? tr("（将覆盖，导入前自动备份）", " (will overwrite after auto-backup)")
                           : tr("（新槽位）", " (new slot)"));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                lp.leftMargin = dp(10);
                row.addView(text(label, 12, R.color.picker_text), lp);
                content.addView(row, matchWrap(dp(6)));
            }
            if (overwriteCount > 0) {
                content.addView(text(tr(
                        "注意：有 " + overwriteCount + " 个现有槽位将被覆盖，覆盖前均会自动备份到 save_backups/。",
                        "Note: " + overwriteCount + " existing slot(s) will be auto-backed up before overwrite."),
                        12, R.color.picker_error), matchWrap(dp(8)));
            }
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        card.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.END);
        Button cancel = button(tr("取消", "Cancel"), false);
        Button confirm = button(tr("确认导入", "Import"), true);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(dp(120), dp(44));
        LinearLayout.LayoutParams okp = new LinearLayout.LayoutParams(dp(140), dp(44));
        okp.leftMargin = dp(10);
        buttons.addView(cancel, cp);
        buttons.addView(confirm, okp);
        card.addView(buttons, matchWrap(dp(12)));

        cancel.setOnClickListener(v -> dialog.dismiss());
        confirm.setOnClickListener(v -> {
            String targetOverride = (targetSlotGroup != null && targetSlotValues != null)
                    ? checkedChoice(targetSlotGroup, targetSlotValues, 5000)
                    : null;
            dialog.dismiss();
            performSaveImport(targetXuid, plan, targetOverride);
        });

        dialog.setContentView(card);
        android.view.Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
            window.setLayout(Math.min(dp(600), (int) (metrics.widthPixels * 0.90f)),
                    (int) (metrics.heightPixels * 0.88f));
        }
        dialog.show();
    }

    private void performSaveImport(String targetXuid, SaveManager.ImportPlan plan,
                                   String targetSlotOverride) {
        setBusy(true, tr("正在写入存档（含自动备份与 XUID 适配）...", "Importing saves..."));
        new Thread(() -> {
            SaveManager.ImportOutcome outcome = null;
            String err = null;
            try {
                outcome = SaveManager.executeImport(
                        mDataRoot, targetXuid, plan.slots, targetSlotOverride, appVersionName());
            } catch (IOException | RuntimeException e) {
                Log.e(TAG, "save import failed", e);
                err = e.getMessage();
            }
            final SaveManager.ImportOutcome finalOutcome = outcome;
            final String finalErr = err;
            mMain.post(() -> {
                setBusy(false, null);
                if (finalOutcome != null) {
                    toast(tr("成功导入 " + finalOutcome.importedCount + " 个存档到"
                                    + saveProfileLabel(finalOutcome.targetXuid)
                                    + (finalOutcome.backedUpCount > 0
                                       ? ("（已自动备份 " + finalOutcome.backedUpCount + " 个原存档）")
                                       : "") + "。",
                            "Imported " + finalOutcome.importedCount + " save(s) to "
                                    + saveProfileLabel(finalOutcome.targetXuid)
                                    + (finalOutcome.backedUpCount > 0
                                       ? (" (" + finalOutcome.backedUpCount + " backed up)")
                                       : "") + "."));
                    refreshSaveManagerList();
                } else {
                    toast(tr("导入失败：", "Import failed: ") + finalErr);
                }
            });
        }, "SaveImport").start();
    }

    // ------------------------------------------------------------------- play

    // Experimental speed settings, kept by the launcher and passed to the game
    // as arguments when it starts (LibertyActivity.applyPerformanceTestArguments).
    private static final String PERF_PREFERENCES = "performance_test";
    private static final String PERF_SHADOWS_OFF = "sun_shadows_off";
    private static final String PERF_HALF_DRAW_DISTANCE = "half_draw_distance";
    private static final String PERF_GPU_TURBO = "gpu_turbo";
    private static final String PERF_SUSTAINED = "sustained_performance";
    private static final String PERF_THERMAL_GUARD = "thermal_guard";
    private static final String PERF_SAFE_MODE = "safe_mode";
    private static final String PERF_WATER_REFLECTIONS = "water_reflection_interval";
    private static final String PERF_OTHER_REFLECTIONS = "other_reflection_interval";

    private android.content.SharedPreferences perfTestPreferences() {
        return getSharedPreferences(PERF_PREFERENCES, Context.MODE_PRIVATE);
    }

    private void showPerformanceTestSettings() {
        android.content.SharedPreferences perf = perfTestPreferences();
        android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(14), dp(18), dp(14));
        card.setBackground(rounded(color(R.color.picker_card), dp(10)));

        TextView title = text(tr("性能测试实验选项", "Performance test settings"), 18, R.color.picker_text);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(title);
        card.addView(text(tr(
                "警告：以下选项仅供低端设备排查性能使用，会显著破坏画面表现甚至引发异常；若已能稳 30 帧请勿启用。",
                "WARNING!!! For lower-end devices and endorsed ONLY for testing. SHIT "
                        + "WILL BREAK, and by shit I mean almost all visuals. If you have stable 30fps "
                        + "please don't touch it, or your game will look like a potato, and a very ugly one "
                        + "a that with tons of other visual bugs and crashes. Issues made with any of these "
                        + "settings probably will be skipped on Github. You have been warned, have fun then:"),
                12, R.color.picker_error), matchWrap(dp(4)));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);

        android.widget.CheckBox drawDistance = styledCheck(
                tr("视距减半 (0.5)", "Draw distance 0.5"),
                tr("固定为 0.5 倍视距并关闭动态视距。",
                        "Fixed half draw distance; the dynamic draw distance is turned off."),
                perf.getBoolean(PERF_HALF_DRAW_DISTANCE, false));
        panel.addView(drawDistance, matchWrap(dp(10)));
        android.widget.CheckBox shadows = styledCheck(
                tr("关闭太阳阴影", "Sun shadows off"),
                tr("不绘制太阳阴影贴图。", "Nothing casts a sun shadow; the shadow map is not drawn."),
                perf.getBoolean(PERF_SHADOWS_OFF, false));
        panel.addView(shadows, matchWrap(dp(4)));
        android.widget.CheckBox turbo = styledCheck(
                tr("GPU 满频模式", "GPU turbo"),
                tr("保持 Adreno GPU 最高频率，会明显增加发热与耗电。",
                        "Keeps the Adreno GPU at its highest clock. More heat and battery use."),
                perf.getBoolean(PERF_GPU_TURBO, false));
        panel.addView(turbo, matchWrap(dp(4)));
        android.widget.CheckBox sustained = styledCheck(
                tr("持续性能模式", "Sustained performance mode"),
                tr("请求系统维持可长期稳频的时钟（若设备支持），更凉爽但峰值略低。",
                        "Asks Android for steady clocks the device can hold without throttling "
                                + "(where supported). Cooler, but the peak speed may be lower."),
                perf.getBoolean(PERF_SUSTAINED, false));
        panel.addView(sustained, matchWrap(dp(4)));
        android.widget.CheckBox thermalGuard = styledCheck(
                tr("温控降视距保护", "Thermal guard"),
                tr("在设备接近降频前提前降低视距，降温后恢复。",
                        "Lowers the draw distance before the device starts throttling and restores it "
                                + "after it has cooled down."),
                perf.getBoolean(PERF_THERMAL_GUARD, false));
        panel.addView(thermalGuard, matchWrap(dp(4)));
        android.widget.CheckBox safeMode = styledCheck(
                tr("安全模式（提交 Bug 用）", "Safe mode (for bug reports)"),
                tr("关闭移植版的加速捷径与游戏性绕过，速度会更慢。",
                        "Turns off the port's speed shortcuts and gameplay tweaks. Slower. If a bug is "
                                + "gone in safe mode, mention it in your issue."),
                perf.getBoolean(PERF_SAFE_MODE, false));
        panel.addView(safeMode, matchWrap(dp(4)));

        RadioGroup water = intervalChoice(panel, tr("水面反射刷新频率", "Water reflections"),
                perf.getInt(PERF_WATER_REFLECTIONS, 1), 1000);
        RadioGroup other = intervalChoice(panel, tr("车身与玻璃反射刷新频率",
                "Other reflections (cars, windows)"),
                perf.getInt(PERF_OTHER_REFLECTIONS, 1), 2000);
        panel.addView(text(tr("关闭时表面仅显示纯色，不绘制反射。",
                "Off: the surface shows a plain colour instead of a reflection."),
                12, R.color.picker_muted), matchWrap(dp(4)));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(panel);
        card.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.END);
        Button cancel = button(tr("取消", "Cancel"), false);
        Button save = button(tr("保存", "Save"), true);
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(dp(120), dp(44));
        LinearLayout.LayoutParams saveParams = new LinearLayout.LayoutParams(dp(120), dp(44));
        saveParams.leftMargin = dp(10);
        buttons.addView(cancel, cancelParams);
        buttons.addView(save, saveParams);
        card.addView(buttons, matchWrap(dp(12)));

        cancel.setOnClickListener(v -> dialog.dismiss());
        save.setOnClickListener(v -> {
            perf.edit()
                    .putBoolean(PERF_HALF_DRAW_DISTANCE, drawDistance.isChecked())
                    .putBoolean(PERF_SHADOWS_OFF, shadows.isChecked())
                    .putBoolean(PERF_GPU_TURBO, turbo.isChecked())
                    .putBoolean(PERF_SUSTAINED, sustained.isChecked())
                    .putBoolean(PERF_THERMAL_GUARD, thermalGuard.isChecked())
                    .putBoolean(PERF_SAFE_MODE, safeMode.isChecked())
                    .putInt(PERF_WATER_REFLECTIONS, checkedInterval(water, 1000))
                    .putInt(PERF_OTHER_REFLECTIONS, checkedInterval(other, 2000))
                    .apply();
            dialog.dismiss();
        });

        dialog.setContentView(card);
        android.view.Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
            window.setLayout(Math.min(dp(560), (int) (metrics.widthPixels * 0.9f)),
                    (int) (metrics.heightPixels * 0.9f));
        }
        dialog.show();
        save.requestFocus();
    }

    /** A check box in the launcher's style: label, muted note, gamepad focus outline. */
    private android.widget.CheckBox styledCheck(String label, String note, boolean checked) {
        android.widget.CheckBox box = new android.widget.CheckBox(this);
        android.text.SpannableStringBuilder text = new android.text.SpannableStringBuilder(label);
        text.append('\n');
        int start = text.length();
        text.append(note);
        text.setSpan(new android.text.style.RelativeSizeSpan(0.8f), start, text.length(), 0);
        text.setSpan(new android.text.style.ForegroundColorSpan(color(R.color.picker_muted)),
                start, text.length(), 0);
        box.setText(text);
        box.setTextColor(color(R.color.picker_text));
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        box.setPadding(dp(6), dp(8), dp(6), dp(8));
        box.setBackground(focusBackground(Color.TRANSPARENT));
        box.setFocusable(true);
        box.setChecked(checked);
        return box;
    }

    // Every frame / every 2nd / every 3rd frame / off; radio ids are base + 10 + interval.
    private RadioGroup intervalChoice(LinearLayout panel, String title, int current, int idBase) {
        TextView heading = text(title, 15, R.color.picker_text);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        panel.addView(heading, matchWrap(dp(14)));
        RadioGroup group = new RadioGroup(this);
        String[] labels = {
                tr("每帧更新", "Every frame"),
                tr("每 2 帧更新", "Every 2nd frame"),
                tr("每 3 帧更新", "Every 3rd frame"),
                tr("关闭", "Off")};
        int[] intervals = {1, 2, 3, 0};
        for (int i = 0; i < labels.length; ++i) {
            RadioButton choice = new RadioButton(this);
            choice.setId(idBase + 10 + intervals[i]);
            choice.setText(labels[i]);
            choice.setTextColor(color(R.color.picker_text));
            choice.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            choice.setPadding(dp(6), dp(6), dp(6), dp(6));
            choice.setBackground(focusBackground(Color.TRANSPARENT));
            choice.setFocusable(true);
            group.addView(choice);
        }
        boolean known = false;
        for (int interval : intervals) known |= interval == current;
        group.check(idBase + 10 + (known ? current : 1));
        panel.addView(group, matchWrap(dp(4)));
        return group;
    }

    private static int checkedInterval(RadioGroup group, int idBase) {
        int interval = group.getCheckedRadioButtonId() - idBase - 10;
        return interval >= 0 && interval <= 3 ? interval : 1;
    }

    private void showEpisodeLaunch() {
        if (mBusy || Installer.running()) return;
        List<String> labels = new ArrayList<>();
        List<String> episodes = new ArrayList<>();
        if (mInstalled && mInstallSummary != null) {
            if (mInstallSummary.tladReady) {
                labels.add(tr("失落与诅咒（TLAD）", "The Lost and Damned (TLAD)"));
                episodes.add("tlad");
            }
            if (mInstallSummary.tbogtReady) {
                labels.add(tr("夜生活之曲（TBoGT）", "The Ballad of Gay Tony (TBoGT)"));
                episodes.add("tbogt");
            }
        }
        if (episodes.isEmpty()) {
            toast(tr("请先安装要进入的资料片。", "Install an episode before launching it."));
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(tr("直接进入资料片", "Play an episode"))
                .setItems(labels.toArray(new String[0]), (dialog, which) ->
                        play(false, false, episodes.get(which)))
                .setNegativeButton(tr("取消", "Cancel"), null)
                .show();
    }

    private void play(boolean debugLog) {
        Intent launcher = getIntent();
        String episode = launcher.getBooleanExtra("play", false)
                ? launcher.getStringExtra(LibertyActivity.EXTRA_START_EPISODE) : null;
        if (episode != null) launcher.removeExtra(LibertyActivity.EXTRA_START_EPISODE);
        play(debugLog, false, episode);
    }

    private void play(boolean debugLog, boolean systemDriverRetry, String episode) {
        if (mBusy) return;
        if (Installer.running()) {
            toast(tr("游戏正在安装中。", "The game is being installed."));
            return;
        }
        if (mInstallerReady && !mInstalled) {
            toast(tr("请先在右侧面板安装游戏。", "Install the game first (Game panel on the right)."));
            return;
        }
        setBusy(true, tr("正在启动...", "Starting..."));
        new Thread(() -> {
            // A game process from an earlier session keeps the driver it
            // started with; end it so this launch uses the current choice.
            stopGameProcess();
            DebugLog.stopLeftovers(mDataRoot);
            mMain.post(() -> {
                setBusy(false, null);
                Intent intent = new Intent(this, LibertyActivity.class);
                if (systemDriverRetry) intent.putExtra(LibertyActivity.EXTRA_SYSTEM_DRIVER_RETRY, true);
                if (LibertyActivity.isDirectEpisode(episode)) {
                    intent.putExtra(LibertyActivity.EXTRA_START_EPISODE, episode);
                }
                // One-shot overrides for device tests. Do not persist the ADB override.
                if (getIntent().getBooleanExtra("play", false)
                        && getIntent().getBooleanExtra(LibertyActivity.EXTRA_ZH_MENU, false)) {
                    intent.putExtra(LibertyActivity.EXTRA_ZH_MENU, true);
                    getIntent().removeExtra(LibertyActivity.EXTRA_ZH_MENU);
                }
                if (getIntent().getBooleanExtra("play", false)
                        && getIntent().getBooleanExtra(LibertyActivity.EXTRA_ZH_FULL, false)) {
                    intent.putExtra(LibertyActivity.EXTRA_ZH_FULL, true);
                    getIntent().removeExtra(LibertyActivity.EXTRA_ZH_FULL);
                }
                if (debugLog) intent.putExtra(LibertyActivity.EXTRA_DEBUG_LOG, true);
                boolean showTrainer = getPreferences(MODE_PRIVATE)
                        .getBoolean(LibertyActivity.EXTRA_TRAINER, false);
                if (getIntent().getBooleanExtra("play", false)
                        && getIntent().hasExtra(LibertyActivity.EXTRA_TRAINER)) {
                    // One launch only. This changes visibility and never runs an action.
                    showTrainer = getIntent().getBooleanExtra(LibertyActivity.EXTRA_TRAINER, false);
                    getIntent().removeExtra(LibertyActivity.EXTRA_TRAINER);
                }
                intent.putExtra(LibertyActivity.EXTRA_TRAINER, showTrainer);
                boolean quickResume = getPreferences(MODE_PRIVATE)
                        .getBoolean(LibertyActivity.EXTRA_QUICK_RESUME, false);
                if (getIntent().getBooleanExtra("play", false)
                        && getIntent().hasExtra(LibertyActivity.EXTRA_QUICK_RESUME)) {
                    quickResume = getIntent().getBooleanExtra(LibertyActivity.EXTRA_QUICK_RESUME, false);
                    getIntent().removeExtra(LibertyActivity.EXTRA_QUICK_RESUME);
                }
                intent.putExtra(LibertyActivity.EXTRA_QUICK_RESUME, quickResume);
                android.content.SharedPreferences perf = perfTestPreferences();
                intent.putExtra(LibertyActivity.EXTRA_SHADOWS_OFF, perf.getBoolean(PERF_SHADOWS_OFF, false));
                intent.putExtra(LibertyActivity.EXTRA_HALF_DRAW_DISTANCE,
                        perf.getBoolean(PERF_HALF_DRAW_DISTANCE, false));
                if (perf.contains(PERF_GPU_TURBO)) {
                    intent.putExtra(LibertyActivity.EXTRA_GPU_TURBO, perf.getBoolean(PERF_GPU_TURBO, false));
                }
                intent.putExtra(LibertyActivity.EXTRA_SUSTAINED, perf.getBoolean(PERF_SUSTAINED, false));
                if (perf.contains(PERF_THERMAL_GUARD)) {
                    intent.putExtra(LibertyActivity.EXTRA_THERMAL_GUARD,
                            perf.getBoolean(PERF_THERMAL_GUARD, false));
                }
                intent.putExtra(LibertyActivity.EXTRA_SAFE_MODE, perf.getBoolean(PERF_SAFE_MODE, false));
                intent.putExtra(LibertyActivity.EXTRA_WATER_REFLECTION_INTERVAL,
                        perf.getInt(PERF_WATER_REFLECTIONS, 1));
                intent.putExtra(LibertyActivity.EXTRA_OTHER_REFLECTION_INTERVAL,
                        perf.getInt(PERF_OTHER_REFLECTIONS, 1));
                startActivity(intent);
            });
        }, "LaunchGame").start();
    }

    private void stopGameProcess() {
        ActivityManager manager = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        if (manager == null) return;
        String gameProcess = getPackageName() + GAME_PROCESS_SUFFIX;
        for (int attempt = 0; attempt < 40; ++attempt) {
            boolean running = false;
            List<ActivityManager.RunningAppProcessInfo> processes = manager.getRunningAppProcesses();
            if (processes != null) {
                for (ActivityManager.RunningAppProcessInfo info : processes) {
                    if (gameProcess.equals(info.processName)) {
                        running = true;
                        android.os.Process.killProcess(info.pid);
                    }
                }
            }
            if (!running) return;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                return;
            }
        }
        Log.w(TAG, "the previous game process did not exit in time");
    }

    // --------------------------------------------------------------- controls

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_UP) {
            switch (event.getKeyCode()) {
                case KeyEvent.KEYCODE_BUTTON_START:
                    play(false);
                    return true;
                case KeyEvent.KEYCODE_BUTTON_A: {
                    View focused = getCurrentFocus();
                    if (focused != null) focused.performClick();
                    return true;
                }
                case KeyEvent.KEYCODE_BUTTON_B:
                    if (Installer.running()) {
                        toast(tr("游戏正在安装中。", "The game is being installed."));
                    } else {
                        finish();
                    }
                    return true;
                default:
                    break;
            }
        } else if (event.getAction() == KeyEvent.ACTION_DOWN) {
            switch (event.getKeyCode()) {
                case KeyEvent.KEYCODE_BUTTON_START:
                case KeyEvent.KEYCODE_BUTTON_A:
                case KeyEvent.KEYCODE_BUTTON_B:
                    return true;
                default:
                    break;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    // ---------------------------------------------------------------- helpers

    private void setBusy(boolean busy, String text) {
        mBusy = busy;
        mPlay.setEnabled(!busy);
        mPlay.setAlpha(busy || (mInstallerReady && !mInstalled) ? 0.5f : 1f);
    }

    private void toast(String message) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show();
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

    private TextView text(String value, int sp, int colorRes) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTextColor(color(colorRes));
        return view;
    }

    private Button button(String label, boolean primary) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextColor(primary ? Color.BLACK : color(R.color.picker_text));
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setBackground(focusBackground(primary ? 0xFFE6E6E6 : 0xFF30363D));
        button.setFocusable(true);
        return button;
    }

    /** A rounded fill with a bright outline while focused, for gamepad navigation. */
    private StateListDrawable focusBackground(int fill) {
        GradientDrawable normal = rounded(fill, dp(8));
        GradientDrawable focused = rounded(fill, dp(8));
        focused.setStroke(dp(3), 0xFF3FA9F5);
        GradientDrawable pressed = rounded(fill == Color.TRANSPARENT ? 0x33FFFFFF : fill, dp(8));
        pressed.setStroke(dp(3), 0xFFFFFFFF);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] {android.R.attr.state_pressed}, pressed);
        states.addState(new int[] {android.R.attr.state_focused}, focused);
        states.addState(new int[] {}, normal);
        return states;
    }

    private static GradientDrawable rounded(int fill, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(radius);
        return drawable;
    }

    private LinearLayout.LayoutParams matchWrap(int topMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = topMargin;
        return params;
    }

    private int color(int res) {
        return getResources().getColor(res, getTheme());
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics()));
    }

    private static String join(String... parts) {
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (part == null || part.isEmpty()) continue;
            if (out.length() > 0) out.append(" | ");
            out.append(part);
        }
        return out.toString();
    }

    private static String readFirstLine(File file) {
        if (!file.isFile()) return null;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            return line == null ? null : line.replace("﻿", "").trim();
        } catch (IOException e) {
            return null;
        }
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteRecursively(child);
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}

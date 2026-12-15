package com.libertyrecomp;

import android.app.Activity;
import android.app.ActivityManager;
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
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.app.AlertDialog;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.LinearLayout;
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
import java.util.List;
import java.util.Locale;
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
 * {@code turnip} (bundled), {@code system}, or {@code custom:NAME} for a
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
                tr("本体游戏（光盘镜像 .iso）", "Base game (disc image .iso)"),
                tr("Title Update 8（升级补丁）", "Title Update 8"),
                tr("失落与诅咒 TLAD（可选 DLC）", "The Lost and Damned (optional)"),
                tr("夜生活之曲 TBoGT（可选 DLC）", "The Ballad of Gay Tony (optional)")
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
            boolean loaded = Installer.load(this);
            mMain.post(() -> {
                mInstallerReady = loaded;
                refreshInstall();
            });
        }, "InstallerLoad").start();
        // `am start ... --ez play true` (the development scripts) goes
        // straight into the game with the current driver choice.
        if (savedInstanceState == null && getIntent().getBooleanExtra("play", false)) play(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshDrivers();
        refreshStatus();
        if (mInstallerReady) refreshInstall();
        refreshCrash();
        refreshGraphicsSummary();
        mMain.removeCallbacks(mStopDebugLog);
        mMain.postDelayed(mStopDebugLog, 10000);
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

    /** A small GitHub mark and the author's name, opening the project page. */
    private View buildGithubFooter() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        row.setPadding(dp(8), dp(4), dp(8), dp(4));
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_github);
        row.addView(mark, new LinearLayout.LayoutParams(dp(16), dp(16)));
        TextView name = text("vaduur", 13, R.color.picker_muted);
        LinearLayout.LayoutParams nameParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nameParams.leftMargin = dp(6);
        row.addView(name, nameParams);
        row.setFocusable(true);
        row.setBackground(focusBackground(Color.TRANSPARENT));
        row.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/vaduur/LibertyRecompAndroid")));
            } catch (Exception e) {
                toast("github.com/vaduur/LibertyRecompAndroid");
            }
        });
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setGravity(Gravity.CENTER);
        wrapper.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return wrapper;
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

        Button debugPlay = button(tr("启动游戏（调试日志）", "Play (Debug Log)"), false);
        debugPlay.setOnClickListener(v -> play(true));
        LinearLayout.LayoutParams debugParams = new LinearLayout.LayoutParams(dp(260), dp(44));
        debugParams.topMargin = dp(10);
        left.addView(debugPlay, debugParams);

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
                "支持 AdrenoTools 驱动包（含 .so 与 meta.json 的 zip）。游戏需要 Vulkan 1.2；"
                        + "若选定驱动无法启动，将自动回落到设备系统驱动。",
                "Turnip packages for AdrenoTools (a zip with a .so and meta.json) "
                        + "work here. The game needs Vulkan 1.2; if a driver cannot start, the game "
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
        // The installer's own check once it is loaded; before that, a quick look.
        boolean installedNow = mInstallerReady ? mInstalled
                : installed != null && installed.length > 0;
        if (installedNow) {
            mStatus.setText(tr("游戏已安装，点击 Play 开始游玩。", "Game installed. Press Play."));
        } else {
            File[] sources = new File(mDataRoot, "install").listFiles();
            boolean disc = false;
            boolean update = false;
            for (File file : sources != null ? sources : new File[0]) {
                if (!file.isFile() || file.getName().startsWith(".")) continue;
                if (file.getName().toLowerCase(Locale.ROOT).endsWith(".iso")) disc = true;
                else update = true;
            }
            if (disc && update) {
                mStatus.setText(tr("已在 install/ 检测到游戏文件，请在右侧点击安装。",
                        "Game files found in install/. Press Install on the right."));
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

    /** A red card that says where the last crash report was saved, with Share. */
    private View buildCrashCard() {
        mCrashCard = new LinearLayout(this);
        mCrashCard.setOrientation(LinearLayout.VERTICAL);
        mCrashCard.setPadding(dp(14), dp(10), dp(14), dp(10));
        android.graphics.drawable.GradientDrawable background = rounded(0x33FF5A5A, dp(10));
        background.setStroke(dp(2), 0xFFFF5A5A);
        mCrashCard.setBackground(background);
        TextView title = text(tr("游戏崩溃 —— 已保存崩溃报告",
                "The game crashed - a crash report was saved"), 15, R.color.picker_text);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        mCrashCard.addView(title);
        mCrashText = text("", 12, R.color.picker_muted);
        mCrashCard.addView(mCrashText, matchWrap(dp(4)));
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button share = button(tr("分享报告", "Share report"), false);
        share.setOnClickListener(v -> shareCrash());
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
                mCrashText.setText(report.headline + tr("\n\n已保存至 Android/data/", "\n\nSaved to Android/data/")
                        + getPackageName() + "/files/crash_reports/" + report.file.getName()
                        + tr("\n可点击「分享报告」导出，或在 GitHub 提交 issue 时附上该文件。",
                        "\nPlease attach it to an issue on GitHub (vaduur/LibertyRecompAndroid), "
                                + "or press Share report to send it from here."));
                mCrashCard.setVisibility(View.VISIBLE);
            });
        }, "CrashReports").start();
    }

    private void shareCrash() {
        if (mCrash == null) return;
        String text = mCrash.text;
        if (text.length() > 100000) text = text.substring(0, 100000) + "\n... (truncated)";
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, "Liberty Recompiled crash report: " + mCrash.headline);
        send.putExtra(Intent.EXTRA_TEXT, text);
        try {
            startActivity(Intent.createChooser(send, "Share crash report"));
        } catch (Exception e) {
            toast("No app to share with. The report is in " + mCrash.file.getAbsolutePath());
        }
    }

    // ----------------------------------------------------------- installation

    private boolean mInstallerReady;
    private boolean mInstalled;
    private boolean mExpanded;
    private final String[] mSources = new String[4];
    private final TextView[] mSourceValues = new TextView[4];
    private Installer.Inspection mInspection;
    private boolean mInspecting;
    private TextView mInstallTitle;
    private TextView mInstallNote;
    private TextView mInspectionText;
    private LinearLayout mInstallBody;
    private LinearLayout mSourceRows;
    private ScrollView mRightScroll;
    private Button mExpand;
    private Button mInstall;
    private Button mCancelInstall;
    private ProgressBar mProgress;
    private TextView mProgressText;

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
        mSourceRows = new LinearLayout(this);
        mSourceRows.setOrientation(LinearLayout.VERTICAL);
        mInstallBody.addView(mSourceRows, matchWrap(0));
        String[] sourceLabels = sourceLabels();
        for (int i = 0; i < sourceLabels.length; ++i) {
            final int index = i;
            TextView label = text(sourceLabels[i], 14, R.color.picker_text);
            mSourceRows.addView(label, matchWrap(dp(12)));
            mSourceValues[i] = text(tr("未选择", "Not selected"), 12, R.color.picker_muted);
            mSourceRows.addView(mSourceValues[i], matchWrap(dp(2)));
            if (i == SOURCE_GAME) {
                mInspectionText = text("", 12, R.color.picker_muted);
                mSourceRows.addView(mInspectionText, matchWrap(dp(2)));
            }
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            Button choose = button(tr("选择文件...", "Choose file..."), false);
            choose.setOnClickListener(v -> chooseSource(index));
            row.addView(choose, new LinearLayout.LayoutParams(0, dp(44), 1f));
            Button clear = button(tr("清除", "Clear"), false);
            clear.setOnClickListener(v -> setSource(index, null));
            LinearLayout.LayoutParams clearParams = new LinearLayout.LayoutParams(dp(100), dp(44));
            clearParams.leftMargin = dp(10);
            row.addView(clear, clearParams);
            mSourceRows.addView(row, matchWrap(dp(6)));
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
                "可从机身存储或 SD 卡任意位置选取文件（首次会请求文件访问权限），也可直接复制到 Android/data/"
                        + getPackageName() + "/files/install/ 目录自动识别。",
                "Files can be picked anywhere on the device storage or an "
                        + "SD card (the app asks for file access once). Alternatively copy them into "
                        + "Android/data/" + getPackageName() + "/files/install/ - they are picked up "
                        + "automatically."), 12, R.color.picker_muted), matchWrap(dp(10)));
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
            String reason = Installer.installState(mDataRoot);
            mMain.post(() -> {
                mInstalled = reason == null;
                preselectFromInstallFolder();
                updateInstallViews(reason);
                refreshStatus();
            });
        }, "InstallState").start();
    }

    private void updateInstallViews(String reason) {
        boolean running = Installer.running();
        mInstallTitle.setText(mInstalled ? tr("游戏已安装", "Game installed") : tr("安装游戏", "Install the game"));
        mInstallNote.setText(mInstalled
                ? tr("GTA IV（含 Title Update 8）已就绪，可随时开始游玩。",
                        "GTA IV with Title Update 8 is installed and ready.")
                : tr("需要美版光盘镜像与 Title Update 8（0.0.8.5）。",
                        "You need your own USA disc image and Title Update 8 (0.0.8.5).")
                        + (reason != null && !reason.equals("not installed")
                        && new File(Installer.installRoot(mDataRoot), "game").exists()
                        ? tr("\n当前安装状态：", "\nCurrent installation: ") + reason : ""));
        boolean showBody = !mInstalled || mExpanded || running;
        mExpand.setVisibility(showBody ? View.GONE : View.VISIBLE);
        mInstallBody.setVisibility(showBody ? View.VISIBLE : View.GONE);
        for (int i = 0; i < mSources.length; ++i) {
            mSourceValues[i].setText(mSources[i] != null ? mSources[i] : tr("未选择", "Not selected"));
        }
        if (mInspecting) {
            mInspectionText.setText(tr("正在校验光盘镜像...", "Checking the disc image..."));
            mInspectionText.setTextColor(0xFFFFC840);
        } else if (mInspection != null && mSources[SOURCE_GAME] != null) {
            mInspectionText.setText(mInspection.summary);
            mInspectionText.setTextColor(mInspection.supported ? 0xFF5AE673 : 0xFFFF5A5A);
        } else {
            mInspectionText.setText("");
        }
        boolean gameReady = mSources[SOURCE_GAME] != null && mInspection != null
                && mInspection.supported && mSources[SOURCE_UPDATE] != null;
        boolean episodesOnly = mInstalled && mSources[SOURCE_GAME] == null
                && mSources[SOURCE_UPDATE] == null
                && (mSources[SOURCE_TLAD] != null || mSources[SOURCE_TBOGT] != null);
        boolean canInstall = !running && !mInspecting && (gameReady || episodesOnly);
        mInstall.setEnabled(canInstall);
        mInstall.setAlpha(canInstall ? 1f : 0.4f);
        mInstall.setText(episodesOnly ? tr("安装资料片", "Install episodes") : tr("开始安装", "Install"));
        mCancelInstall.setVisibility(running ? View.VISIBLE : View.GONE);
        mSourceRows.setVisibility(running ? View.GONE : View.VISIBLE);
        mInstall.setVisibility(running ? View.GONE : View.VISIBLE);
        mProgress.setVisibility(running ? View.VISIBLE : View.GONE);
        if (!running) mProgressText.setText("");
        mPlay.setAlpha(mInstalled && !running ? 1f : 0.5f);
    }

    /** Sources found in files/install/ fill empty rows: the first .iso and the largest other file. */
    private void preselectFromInstallFolder() {
        if (mSources[SOURCE_GAME] != null || mSources[SOURCE_UPDATE] != null) return;
        File[] files = new File(mDataRoot, "install").listFiles();
        if (files == null) return;
        File disc = null;
        File update = null;
        for (File file : files) {
            if (!file.isFile() || file.getName().startsWith(".")) continue;
            if (file.getName().toLowerCase(Locale.ROOT).endsWith(".iso")) {
                if (disc == null) disc = file;
            } else if (update == null || file.length() > update.length()) {
                update = file;
            }
        }
        if (disc == null && update == null) return;
        if (update != null) mSources[SOURCE_UPDATE] = update.getAbsolutePath();
        if (disc != null) setSource(SOURCE_GAME, disc.getAbsolutePath());
    }

    private void setSource(int index, String path) {
        mSources[index] = path;
        if (index == SOURCE_GAME) {
            mInspection = null;
            if (path != null) {
                mInspecting = true;
                new Thread(() -> {
                    Installer.Inspection inspection = Installer.inspect(path);
                    mMain.post(() -> {
                        if (path.equals(mSources[SOURCE_GAME])) {
                            mInspection = inspection;
                            mInspecting = false;
                            updateInstallViews(null);
                        }
                    });
                }, "InspectSource").start();
            } else {
                mInspecting = false;
            }
        }
        updateInstallViews(null);
    }

    @SuppressWarnings("deprecation")
    private void chooseSource(int index) {
        if (!Installer.hasFileAccess(this)) {
            new AlertDialog.Builder(this)
                    .setTitle(tr("授权文件访问", "Allow file access"))
                    .setMessage(tr(
                            "为了从设备存储读取游戏文件，需要授予「所有文件访问权限」。点击前往设置授权后返回。\n\n"
                                    + "也可以直接把文件放进 Android/data/" + getPackageName() + "/files/install/。",
                            "To read the game files from anywhere on this device, Liberty "
                                    + "Recompiled needs access to all files. Android opens the setting "
                                    + "next; enable it and come back.\n\nWithout it, copy the files into "
                                    + "Android/data/" + getPackageName() + "/files/install/ instead."))
                    .setPositiveButton(tr("打开设置", "Open setting"), (d, w) -> Installer.requestFileAccess(this, 2))
                    .setNegativeButton(tr("取消", "Cancel"), null)
                    .show();
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQUEST_SOURCE + index);
        } catch (Exception e) {
            toast(tr("当前设备没有可用的文件选择器。", "No file picker is available on this device."));
        }
    }

    private void onSourcePicked(int index, Uri uri) {
        String path = Installer.pathFromUri(this, uri);
        if (path == null) {
            toast(tr("该文件没有本地路径（可能是网盘文件），请从机身存储或 SD 卡选择。",
                    "This file has no path on the device (cloud storage?). Pick it from the "
                            + "device storage or an SD card."));
            return;
        }
        if (!new File(path).canRead()) {
            toast(tr("无法读取 ", "Cannot read ") + path + tr("，请确认文件访问权限。",
                    ". Check that file access is allowed."));
            return;
        }
        setSource(index, path);
    }

    private void startInstall() {
        boolean episodesOnly = mSources[SOURCE_GAME] == null;
        if (!Installer.start(mSources[SOURCE_GAME], mSources[SOURCE_UPDATE], mSources[SOURCE_TLAD],
                mSources[SOURCE_TBOGT], mDataRoot)) {
            toast(tr("安装任务正在进行中。", "An installation is already running."));
            return;
        }
        Log.i(TAG, "installation started" + (episodesOnly ? " (episodes only)" : ""));
        showInstallProgress();
        mRightScroll.post(() -> mRightScroll.smoothScrollTo(0, 0));
        mCancelInstall.requestFocus();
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
            mInspection = null;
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
                tr("使用设备自带 Vulkan 驱动（需支持 Vulkan 1.2，8xx 机型推荐）",
                        "The device's own Vulkan driver (needs Vulkan 1.2)"));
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
        mDrivers.check(index + 1);
        mDrivers.setOnCheckedChangeListener((group, id) -> onDriverChecked(id));
        updateDriverNote(index);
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
        if (line == null) return DriverBridge.TURNIP;
        String lower = line.toLowerCase(Locale.ROOT);
        if (lower.equals(DriverBridge.SYSTEM)) return DriverBridge.SYSTEM;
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
                onSourcePicked(requestCode - REQUEST_SOURCE, data.getData());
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

    private void refreshGraphicsSummary() {
        if (mGraphicsSummary == null || mDataRoot == null) return;
        ArgsConfig cfg = new ArgsConfig();
        String res = cfg.get("resolution");
        String upscaler = readUpscalerChoice(cfg);
        String fps = cfg.get("gta4_frame_limit");
        String aa = cfg.get("gta4_native_anti_aliasing");
        String audioQ = cfg.get("audio_maxqframes");
        mGraphicsSummary.setText(join(
                res != null ? res : tr("默认分辨率", "Default res"),
                formatUpscalerShort(upscaler),
                fps != null ? ("0".equals(fps) ? tr("不限帧率", "Unlocked") : fps + " FPS")
                        : tr("默认帧率", "Default FPS"),
                aa != null ? "AA: " + aa.toUpperCase(Locale.ROOT) : null,
                audioQ != null ? tr("音频队列 ", "AudioQ ") + audioQ : null));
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

        android.widget.CheckBox zhMenu = styledCheck("中文菜单试验",
                "仅替换本体的「游戏」「新游戏」和「开始」。使用原版游戏文件，下次启动生效。",
                "true".equals(cfg.get("zh_menu_preview")));
        try (InputStream pack = getAssets().open("Resources/zh_menu.bin")) {
            panel.addView(zhMenu, matchWrap(dp(8)));
        } catch (IOException absent) {
            zhMenu.setChecked(false);
        }

        // Full Chinese pack: menus, subtitles, key-based translation. Uses the
        // original USA RPF/XEX; the pack is a separate opt-in asset.
        android.widget.CheckBox zhFull = styledCheck("中文全量（试验）",
                "菜单与字幕全量汉化，按原汉化组译文与字形显示。使用原版游戏文件，下次启动生效。",
                "true".equals(cfg.get("zh_full")));
        try (InputStream pack = getAssets().open("Resources/zh_full.bin")) {
            panel.addView(zhFull, matchWrap(dp(8)));
        } catch (IOException absent) {
            zhFull.setChecked(false);
        }
        zhMenu.setOnCheckedChangeListener((b, on) -> { if (on) zhFull.setChecked(false); });
        zhFull.setOnCheckedChangeListener((b, on) -> { if (on) zhMenu.setChecked(false); });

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
        String curAudioQ = cfg.get("audio_maxqframes");
        RadioGroup audioQGroup = optionChoice(panel, tr("音频缓冲队列深度（音画延迟）",
                "Audio Queue Depth (Latency)"), AUDIO_Q_VALUES, audioQLabels(),
                curAudioQ != null ? curAudioQ : "auto", 3600);
        String curFontScale = cfg.get("gta4_zh_font_scale");
        RadioGroup fontScaleGroup = optionChoice(panel, tr("中文与字幕字体大小",
                "Chinese & Subtitle Font Size"), FONT_SCALE_VALUES, fontScaleLabels(),
                curFontScale != null ? curFontScale : "1.0", 3700);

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
        presetDefault.setOnClickListener(v -> {
            selectOption(resGroup, RES_VALUES, "auto", 3000);
            selectOption(upscalerGroup, UPSCALER_VALUES, "auto", 3100);
            selectOption(aaGroup, AA_VALUES, "auto", 3200);
            selectOption(fpsGroup, FPS_VALUES, "auto", 3300);
            selectOption(drawGroup, DRAW_VALUES, "dynamic", 3400);
            selectOption(densityGroup, DENSITY_VALUES, "0.4", 3500);
            selectOption(audioQGroup, AUDIO_Q_VALUES, "auto", 3600);
            osdCheck.setChecked(true);
            thermalCheck.setChecked(false);
            verboseCheck.setChecked(false);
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

            String audioQVal = checkedChoice(audioQGroup, AUDIO_Q_VALUES, 3600);
            cfg.setOrRemove("audio_maxqframes", "auto".equals(audioQVal) ? null : audioQVal);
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
            cfg.setOrRemove("zh_full", zhFull.isChecked() ? "true" : null);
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
                refreshGraphicsSummary();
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

    private void play(boolean debugLog) {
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

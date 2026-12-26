package com.libertyrecomp;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * In-game floating overlay for the built-in single-player GTA IV trainer.
 * Talks exclusively to game-thread script natives via {@link LibertyActivity} JNI;
 * intercepts touches and keys while open and never touches save files.
 */
final class TrainerOverlay extends FrameLayout {

    // Actions synchronized with glue/rexglue-sdk-main/gta4-recomp/src/gta4_trainer.h
    private static final int ACTION_RESTORE_HEALTH = 1;
    private static final int ACTION_REFILL_ARMOR = 2;
    private static final int ACTION_CLEAR_WANTED = 3;
    private static final int ACTION_REPAIR_VEHICLE = 4;
    private static final int ACTION_SET_AUTO_HEAL = 5;
    private static final int ACTION_SET_GOD_MODE = 6;
    private static final int ACTION_SET_NEVER_WANTED = 7;
    private static final int ACTION_SET_TIME_OF_DAY = 8;
    private static final int ACTION_SHIFT_TIME_HOURS = 9;
    private static final int ACTION_SET_FREEZE_TIME = 10;
    private static final int ACTION_SET_WEATHER = 11;
    private static final int ACTION_ADD_MONEY = 12;
    private static final int ACTION_SET_VEHICLE_GOD_MODE = 13;
    private static final int ACTION_SPAWN_VEHICLE = 14;
    private static final int ACTION_TELEPORT_WAYPOINT = 15;
    private static final int ACTION_NUDGE_FORWARD = 16;
    private static final int ACTION_NUDGE_UP = 17;
    private static final int ACTION_SET_FAST_RELOAD = 18;
    private static final int ACTION_RESET_ALL = 19;

    // Results synchronized with gta4_trainer.h
    private static final int RESULT_IDLE = 0;
    private static final int RESULT_WAITING = 1;
    private static final int RESULT_SUCCESS = 2;
    private static final int RESULT_UNAVAILABLE = 3;
    private static final int RESULT_NETWORK = 4;
    private static final int RESULT_UNVERIFIED = 5;
    private static final int RESULT_NO_VEHICLE = 6;
    private static final int RESULT_BUSY = 7;
    private static final int RESULT_EXPIRED = 8;
    private static final int RESULT_NO_WAYPOINT = 9;
    private static final int RESULT_MODEL_UNSUPPORTED = 10;
    private static final int RESULT_SPAWN_FAILED = 11;

    // State flags synchronized with gta4_trainer.h
    private static final int FLAG_GOD_MODE = 1 << 0;
    private static final int FLAG_NEVER_WANTED = 1 << 1;
    private static final int FLAG_AUTO_HEAL = 1 << 2;
    private static final int FLAG_VEHICLE_GOD_MODE = 1 << 3;
    private static final int FLAG_FREEZE_TIME = 1 << 4;
    private static final int FLAG_FAST_RELOAD = 1 << 5;
    private static final int FLAG_WEATHER_FORCED = 1 << 6;
    private static final int FLAG_NETWORK_ACTIVE = 1 << 7;
    private static final int FLAG_IN_VEHICLE = 1 << 8;
    private static final int FLAG_WORLD_READY = 1 << 9;

    private static final int COLOR_BG_PANEL = 0xF2161B22;
    private static final int COLOR_BG_CARD = 0xFF0D1117;
    private static final int COLOR_BG_BTN = 0xFF21262D;
    private static final int COLOR_BG_ACCENT = 0xFF238636;
    private static final int COLOR_BG_SCRIM = 0x88000000;
    private static final int COLOR_BORDER = 0xFF30363D;
    private static final int COLOR_TEXT = 0xFFF0F6FC;
    private static final int COLOR_MUTED = 0xFF8B949E;
    private static final int COLOR_ERROR = 0xFFFF6B6B;
    private static final int COLOR_WARN = 0xFFD29922;

    private static final String PREFS_NAME = "liberty_trainer_ui";
    private static final String PREF_HANDLE_X = "handle_x";
    private static final String PREF_HANDLE_Y = "handle_y";
    private static final int POLL_MS = 250;

    private static final String[] VEHICLE_NAMES = {
            "Infernus (跑车)", "Comet (跑车)", "Turismo (超跑)", "Sultan RS (改装)",
            "Banshee (跑车)", "NRG-900 (摩托)", "Sanchez (越野摩托)", "Maverick (直升机)",
            "Annihilator (武装机)", "FBI (警车)", "Police (巡逻车)", "Ambulance (救护车)",
            "Hexer (TLAD 摩托)", "Bullet GT (TBoGT)", "Buzzard (TBoGT 武装机)", "APC (TBoGT 装甲车)"
    };
    private static final String[] WEATHER_NAMES = {
            "晴空", "晴朗", "晴风", "多云", "下雨", "小雨", "大雾", "雷暴"
    };

    private interface ToggleBinding {
        void update(int flags);
    }

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final List<ToggleBinding> mToggleBindings = new ArrayList<>();
    private final List<View> mGameplayViews = new ArrayList<>();

    private final TextView mHandle;
    private final FrameLayout mBackdrop;
    private final LinearLayout mPanel;
    private final TextView mTelemetryView;
    private final TextView mStatusView;
    private final TextView mSettingsSummaryView;
    private final LinearLayout[] mTabButtons = new LinearLayout[5];
    private final TextView[] mTabLabels = new TextView[5];
    private final View[] mTabPages = new View[5];

    private boolean mMenuOpen = false;
    private boolean mDestroyed = false;
    private boolean mHandlePositioned = false;
    private int mSafeLeft = 0;
    private int mSafeTop = 0;
    private int mSafeRight = 0;
    private int mSafeBottom = 0;
    private int mPendingResultHint = RESULT_IDLE;
    private long mPendingHintUntilMs = 0;

    private final Runnable mPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (mDestroyed || !mMenuOpen) return;
            refreshState();
            mHandler.postDelayed(this, POLL_MS);
        }
    };

    TrainerOverlay(Context context) {
        super(context);
        setClipChildren(false);
        setClipToPadding(false);

        mHandle = buildHandle(context);
        LayoutParams handleLp = new LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        handleLp.gravity = Gravity.TOP | Gravity.START;
        addView(mHandle, handleLp);

        mBackdrop = new FrameLayout(context);
        mBackdrop.setBackgroundColor(COLOR_BG_SCRIM);
        mBackdrop.setClickable(true);
        mBackdrop.setFocusable(true);
        mBackdrop.setVisibility(GONE);
        mBackdrop.setOnClickListener(v -> close());
        addView(mBackdrop, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mTelemetryView = text(context, "", 11, COLOR_MUTED, false);
        mStatusView = text(context, "就绪（仅限单机）", 12, COLOR_MUTED, false);
        mSettingsSummaryView = text(context, "", 12, COLOR_TEXT, false);

        mPanel = buildPanel(context);
        LayoutParams panelLp = new LayoutParams(dp(400), ViewGroup.LayoutParams.WRAP_CONTENT);
        panelLp.gravity = Gravity.CENTER;
        mBackdrop.addView(mPanel, panelLp);

        selectTab(0);
    }

    boolean isMenuOpen() {
        return mMenuOpen;
    }

    void close() {
        if (!mMenuOpen) return;
        mMenuOpen = false;
        mHandler.removeCallbacks(mPollRunnable);
        mBackdrop.setVisibility(GONE);
        mHandle.setVisibility(VISIBLE);
        try {
            LibertyActivity.nativeTrainerSetMenuOpen(false);
        } catch (UnsatisfiedLinkError ignored) {
        }
    }

    void destroy() {
        close();
        mDestroyed = true;
        mHandler.removeCallbacksAndMessages(null);
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        int left = insets.getSystemWindowInsetLeft();
        int top = insets.getSystemWindowInsetTop();
        int right = insets.getSystemWindowInsetRight();
        int bottom = insets.getSystemWindowInsetBottom();
        if (Build.VERSION.SDK_INT >= 28) {
            DisplayCutout cutout = insets.getDisplayCutout();
            if (cutout != null) {
                left = Math.max(left, cutout.getSafeInsetLeft());
                top = Math.max(top, cutout.getSafeInsetTop());
                right = Math.max(right, cutout.getSafeInsetRight());
                bottom = Math.max(bottom, cutout.getSafeInsetBottom());
            }
        }
        mSafeLeft = left;
        mSafeTop = top;
        mSafeRight = right;
        mSafeBottom = bottom;
        mBackdrop.setPadding(mSafeLeft, mSafeTop, mSafeRight, mSafeBottom);
        updatePanelConstraints();
        post(this::applyHandlePosition);
        return super.onApplyWindowInsets(insets);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        updatePanelConstraints();
        post(this::applyHandlePosition);
    }

    private void open() {
        if (mDestroyed || mMenuOpen) return;
        mMenuOpen = true;
        try {
            LibertyActivity.nativeTrainerSetMenuOpen(true);
        } catch (UnsatisfiedLinkError ignored) {
        }
        updatePanelConstraints();
        mHandle.setVisibility(GONE);
        mBackdrop.setVisibility(VISIBLE);
        mBackdrop.bringToFront();
        refreshState();
        mHandler.removeCallbacks(mPollRunnable);
        mHandler.postDelayed(mPollRunnable, POLL_MS);
    }

    private TextView buildHandle(Context context) {
        TextView btn = new TextView(context);
        btn.setText("修改器");
        btn.setTextColor(COLOR_TEXT);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setPadding(dp(12), dp(7), dp(12), dp(7));
        btn.setBackground(pillDrawable(0xD9161B22, COLOR_BORDER, dp(16)));
        btn.setElevation(dp(4));

        btn.setOnTouchListener(new OnTouchListener() {
            private float downRawX, downRawY;
            private float startTransX, startTransY;
            private boolean dragging;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = event.getRawX();
                        downRawY = event.getRawY();
                        startTransX = v.getTranslationX();
                        startTransY = v.getTranslationY();
                        dragging = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = event.getRawX() - downRawX;
                        float dy = event.getRawY() - downRawY;
                        if (!dragging && (dx * dx + dy * dy) > dp(6) * dp(6)) {
                            dragging = true;
                        }
                        if (dragging) {
                            clampHandleToBounds(startTransX + dx, startTransY + dy);
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (dragging) {
                            saveHandlePosition();
                        } else {
                            open();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        if (dragging) saveHandlePosition();
                        return true;
                }
                return false;
            }
        });
        return btn;
    }

    private void applyHandlePosition() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        if (!mHandlePositioned) {
            SharedPreferences prefs = getContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            float defaultX = mSafeLeft + dp(12);
            float defaultY = mSafeTop + dp(12);
            float x = prefs.getFloat(PREF_HANDLE_X, defaultX);
            float y = prefs.getFloat(PREF_HANDLE_Y, defaultY);
            clampHandleToBounds(x, y);
            mHandlePositioned = true;
        } else {
            clampHandleToBounds(mHandle.getTranslationX(), mHandle.getTranslationY());
        }
    }

    private void clampHandleToBounds(float x, float y) {
        int w = getWidth();
        int h = getHeight();
        int bw = mHandle.getWidth();
        int bh = mHandle.getHeight();
        if (w <= 0 || h <= 0) return;
        float minX = mSafeLeft + dp(6);
        float minY = mSafeTop + dp(6);
        float maxX = Math.max(minX, w - mSafeRight - bw - dp(6));
        float maxY = Math.max(minY, h - mSafeBottom - bh - dp(6));
        mHandle.setTranslationX(Math.max(minX, Math.min(maxX, x)));
        mHandle.setTranslationY(Math.max(minY, Math.min(maxY, y)));
    }

    private void saveHandlePosition() {
        getContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putFloat(PREF_HANDLE_X, mHandle.getTranslationX())
                .putFloat(PREF_HANDLE_Y, mHandle.getTranslationY())
                .apply();
    }

    private void updatePanelConstraints() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0 || mPanel == null) return;
        int availW = Math.max(dp(280), w - mSafeLeft - mSafeRight - dp(32));
        int availH = Math.max(dp(220), h - mSafeTop - mSafeBottom - dp(20));
        LayoutParams lp = (LayoutParams) mPanel.getLayoutParams();
        lp.width = Math.min(dp(430), availW);
        lp.height = Math.min(dp(420), availH);
        mPanel.setLayoutParams(lp);
    }

    private LinearLayout buildPanel(Context context) {
        LinearLayout panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(pillDrawable(COLOR_BG_PANEL, COLOR_BORDER, dp(12)));
        panel.setPadding(dp(12), dp(10), dp(12), dp(10));
        panel.setClickable(true);
        panel.setFocusable(true);
        panel.setElevation(dp(8));

        // Header bar
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = text(context, "Liberty 修改器", 15, COLOR_TEXT, true);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        header.addView(title, titleLp);

        TextView closeBtn = actionButton(context, "×", COLOR_BG_BTN, v -> close());
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        closeBtn.setPadding(dp(11), dp(3), dp(11), dp(4));
        header.addView(closeBtn);
        panel.addView(header);

        mTelemetryView.setSingleLine(true);
        mTelemetryView.setEllipsize(TextUtils.TruncateAt.END);
        mTelemetryView.setPadding(0, dp(2), 0, dp(6));
        panel.addView(mTelemetryView);

        // Tabs bar
        panel.addView(buildTabBar(context));

        // Tab content scroll container
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(true);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        scrollLp.topMargin = dp(8);
        scrollLp.bottomMargin = dp(6);

        FrameLayout contentHost = new FrameLayout(context);
        mTabPages[0] = buildPlayerPage(context);
        mTabPages[1] = buildVehiclePage(context);
        mTabPages[2] = buildWorldPage(context);
        mTabPages[3] = buildTeleportPage(context);
        mTabPages[4] = buildSettingsPage(context);
        for (View page : mTabPages) {
            contentHost.addView(page, new LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        scroll.addView(contentHost);
        panel.addView(scroll, scrollLp);

        // Footer status bar
        View divider = new View(context);
        divider.setBackgroundColor(COLOR_BORDER);
        panel.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));

        mStatusView.setPadding(0, dp(6), 0, 0);
        mStatusView.setMaxLines(2);
        panel.addView(mStatusView);
        return panel;
    }

    private View buildTabBar(Context context) {
        String[] titles = {"玩家", "载具", "世界", "传送", "设置"};
        HorizontalScrollView hsv = new HorizontalScrollView(context);
        hsv.setHorizontalScrollBarEnabled(false);

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < titles.length; i++) {
            final int tabIdx = i;
            LinearLayout tab = new LinearLayout(context);
            tab.setOrientation(LinearLayout.VERTICAL);
            tab.setGravity(Gravity.CENTER);
            tab.setPadding(dp(12), dp(6), dp(12), dp(6));
            TextView tv = text(context, titles[i], 13, COLOR_MUTED, true);
            tab.addView(tv);
            tab.setOnClickListener(v -> selectTab(tabIdx));

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i + 1 < titles.length) lp.rightMargin = dp(6);
            row.addView(tab, lp);
            mTabButtons[i] = tab;
            mTabLabels[i] = tv;
        }
        hsv.addView(row);
        return hsv;
    }

    private void selectTab(int index) {
        for (int i = 0; i < mTabPages.length; i++) {
            boolean active = (i == index);
            mTabPages[i].setVisibility(active ? VISIBLE : GONE);
            mTabButtons[i].setBackground(pillDrawable(
                    active ? COLOR_BG_ACCENT : COLOR_BG_CARD,
                    active ? COLOR_BG_ACCENT : COLOR_BORDER,
                    dp(8)));
            mTabLabels[i].setTextColor(active ? COLOR_TEXT : COLOR_MUTED);
        }
    }

    private View buildPlayerPage(Context context) {
        LinearLayout page = verticalBox(context);
        page.addView(toggleRow(context, "无敌模式", "角色无敌与全伤害免疫",
                FLAG_GOD_MODE, ACTION_SET_GOD_MODE));
        page.addView(toggleRow(context, "自动回血", "受伤时周期性补满生命",
                FLAG_AUTO_HEAL, ACTION_SET_AUTO_HEAL));
        page.addView(execRow(context, "恢复生命", "立即补满角色生命值",
                "执行", ACTION_RESTORE_HEALTH, 0, 0));
        page.addView(execRow(context, "补满护甲", "立即补满防弹衣",
                "执行", ACTION_REFILL_ARMOR, 0, 0));
        page.addView(execRow(context, "清除通缉", "立即消除当前通缉星级",
                "执行", ACTION_CLEAR_WANTED, 0, 0));
        page.addView(toggleRow(context, "永不通缉", "锁定最高 0 星并无视警察",
                FLAG_NEVER_WANTED, ACTION_SET_NEVER_WANTED));
        page.addView(toggleRow(context, "快速换弹", "加快武器装填速度",
                FLAG_FAST_RELOAD, ACTION_SET_FAST_RELOAD));

        // Money row with two quick increments
        LinearLayout moneyRow = cardRow(context);
        LinearLayout labels = rowLabelBlock(context, "修改金钱", "增加当前单机角色现金");
        moneyRow.addView(labels, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView add10k = actionButton(context, "+$1万", COLOR_BG_BTN,
                v -> submit(ACTION_ADD_MONEY, 10000, 0));
        TextView add100k = actionButton(context, "+$10万", COLOR_BG_ACCENT,
                v -> submit(ACTION_ADD_MONEY, 100000, 0));
        mGameplayViews.add(add10k);
        mGameplayViews.add(add100k);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.rightMargin = dp(6);
        moneyRow.addView(add10k, btnLp);
        moneyRow.addView(add100k);
        page.addView(moneyRow);
        return page;
    }

    private View buildVehiclePage(Context context) {
        LinearLayout page = verticalBox(context);
        page.addView(execRow(context, "修复当前车辆", "修好车身/引擎并清洗污渍",
                "执行", ACTION_REPAIR_VEHICLE, 0, 0));
        page.addView(toggleRow(context, "车辆无敌", "当前载具防爆防弹防撞",
                FLAG_VEHICLE_GOD_MODE, ACTION_SET_VEHICLE_GOD_MODE));

        TextView spawnTitle = text(context, "生成载具（生成在角色前方）", 12, COLOR_MUTED, true);
        spawnTitle.setPadding(dp(2), dp(6), 0, dp(4));
        page.addView(spawnTitle);

        for (int i = 0; i < VEHICLE_NAMES.length; i += 2) {
            LinearLayout pair = new LinearLayout(context);
            pair.setOrientation(LinearLayout.HORIZONTAL);
            pair.addView(gridActionButton(context, VEHICLE_NAMES[i], ACTION_SPAWN_VEHICLE, i, 0, true));
            if (i + 1 < VEHICLE_NAMES.length) {
                pair.addView(gridActionButton(context, VEHICLE_NAMES[i + 1], ACTION_SPAWN_VEHICLE, i + 1, 0, false));
            } else {
                pair.addView(new View(context), new LinearLayout.LayoutParams(0, 1, 1f));
            }
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.bottomMargin = dp(6);
            page.addView(pair, rowLp);
        }
        return page;
    }

    private View buildWorldPage(Context context) {
        LinearLayout page = verticalBox(context);

        // Time shift row
        LinearLayout shiftRow = cardRow(context);
        shiftRow.addView(rowLabelBlock(context, "时间拨动", "按小时增减当前时间"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView minusHour = actionButton(context, "-1 小时", COLOR_BG_BTN,
                v -> submit(ACTION_SHIFT_TIME_HOURS, -1, 0));
        TextView plusHour = actionButton(context, "+1 小时", COLOR_BG_BTN,
                v -> submit(ACTION_SHIFT_TIME_HOURS, 1, 0));
        mGameplayViews.add(minusHour);
        mGameplayViews.add(plusHour);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.rightMargin = dp(6);
        shiftRow.addView(minusHour, mlp);
        shiftRow.addView(plusHour);
        page.addView(shiftRow);

        page.addView(toggleRow(context, "冻结时间", "保持当前游戏内时刻不变",
                FLAG_FREEZE_TIME, ACTION_SET_FREEZE_TIME));

        // Time presets
        LinearLayout timeGrid = new LinearLayout(context);
        timeGrid.setOrientation(LinearLayout.HORIZONTAL);
        int[] presetHours = {6, 12, 18, 0};
        String[] presetLabels = {"06:00", "12:00", "18:00", "00:00"};
        for (int i = 0; i < presetHours.length; i++) {
            final int h = presetHours[i];
            TextView b = actionButton(context, presetLabels[i], COLOR_BG_BTN,
                    v -> submit(ACTION_SET_TIME_OF_DAY, h, 0));
            mGameplayViews.add(b);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i + 1 < presetHours.length) lp.rightMargin = dp(6);
            timeGrid.addView(b, lp);
        }
        LinearLayout.LayoutParams tgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tgLp.bottomMargin = dp(8);
        page.addView(timeGrid, tgLp);

        // Weather section
        LinearLayout weatherHeader = cardRow(context);
        weatherHeader.addView(rowLabelBlock(context, "天气设置", "锁定天气或恢复游戏自然变化"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView releaseWeather = actionButton(context, "恢复自动", COLOR_BG_BTN,
                v -> submit(ACTION_SET_WEATHER, -1, 0));
        mGameplayViews.add(releaseWeather);
        weatherHeader.addView(releaseWeather);
        page.addView(weatherHeader);

        for (int i = 0; i < WEATHER_NAMES.length; i += 2) {
            LinearLayout pair = new LinearLayout(context);
            pair.setOrientation(LinearLayout.HORIZONTAL);
            pair.addView(gridActionButton(context, WEATHER_NAMES[i], ACTION_SET_WEATHER, i, 0, true));
            pair.addView(gridActionButton(context, WEATHER_NAMES[i + 1], ACTION_SET_WEATHER, i + 1, 0, false));
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.bottomMargin = dp(6);
            page.addView(pair, rowLp);
        }
        return page;
    }

    private View buildTeleportPage(Context context) {
        LinearLayout page = verticalBox(context);
        page.addView(execRow(context, "地图标记点传送", "传送至紫色 GPS 标记点并自动探地落点",
                "传送", ACTION_TELEPORT_WAYPOINT, 0, 0));
        page.addView(execRow(context, "向前推进 5 米", "沿当前面向前移动（穿墙/脱困）",
                "推进", ACTION_NUDGE_FORWARD, 0, 0));
        page.addView(execRow(context, "向上抬升 5 米", "垂直上移 5 米避免卡入地面",
                "上移", ACTION_NUDGE_UP, 0, 0));
        return page;
    }

    private View buildSettingsPage(Context context) {
        LinearLayout page = verticalBox(context);

        LinearLayout summaryCard = cardRow(context);
        summaryCard.setOrientation(LinearLayout.VERTICAL);
        summaryCard.addView(text(context, "运行状态与安全策略", 13, COLOR_TEXT, true));
        mSettingsSummaryView.setPadding(0, dp(4), 0, 0);
        summaryCard.addView(mSettingsSummaryView);
        page.addView(summaryCard);

        LinearLayout postFx = cardRow(context);
        postFx.addView(rowLabelBlock(context, "FX 滤镜", "局内实时调色，设置自动保存"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout fxControls = verticalBox(context);
        postFx.addView(actionButton(context, "调整", COLOR_BG_BTN, v -> {
            TextView button = (TextView) v;
            if (fxControls.getChildCount() == 0) {
                // Keep the sliders in this window so SDL keeps presenting during adjustment.
                fxControls.addView(PostFxSettings.inlineControls(context));
                button.setText("收起");
            } else {
                fxControls.removeAllViews();
                button.setText("调整");
            }
        }));
        page.addView(postFx);
        page.addView(fxControls);

        page.addView(execRow(context, "重置全部修改状态", "立即关闭无敌/永不通缉/车辆保护/天气时间锁定",
                "重置", ACTION_RESET_ALL, 0, 0));

        LinearLayout notesCard = cardRow(context);
        notesCard.setOrientation(LinearLayout.VERTICAL);
        notesCard.addView(text(context, "说明", 13, COLOR_TEXT, true));
        TextView notes = text(context,
                "• 覆盖本体 GTA IV、TLAD 与 TBoGT。\n"
                        + "• 菜单打开时拦截屏幕触控与返回键，防止误触游戏。\n"
                        + "• 仅限单机模式，进入联机或大厅自动禁用。\n"
                        + "• 切换 DLC 或重新读档会自动清空激活开关，不修改任何存档文件。",
                11, COLOR_MUTED, false);
        notes.setPadding(0, dp(4), 0, 0);
        notesCard.addView(notes);
        page.addView(notesCard);
        return page;
    }

    private LinearLayout verticalBox(Context context) {
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }

    private LinearLayout cardRow(Context context) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(pillDrawable(COLOR_BG_CARD, COLOR_BORDER, dp(8)));
        row.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(6);
        row.setLayoutParams(lp);
        return row;
    }

    private LinearLayout rowLabelBlock(Context context, String title, String subtitle) {
        LinearLayout col = new LinearLayout(context);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(0, 0, dp(8), 0);
        col.addView(text(context, title, 13, COLOR_TEXT, true));
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = text(context, subtitle, 11, COLOR_MUTED, false);
            sub.setPadding(0, dp(1), 0, 0);
            col.addView(sub);
        }
        return col;
    }

    private View execRow(Context context, String title, String subtitle,
                         String buttonText, int action, int arg0, int arg1) {
        LinearLayout row = cardRow(context);
        row.addView(rowLabelBlock(context, title, subtitle),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView btn = actionButton(context, buttonText, COLOR_BG_BTN,
                v -> submit(action, arg0, arg1));
        if (action != ACTION_RESET_ALL) {
            mGameplayViews.add(btn);
        }
        row.addView(btn);
        return row;
    }

    private View toggleRow(Context context, String title, String subtitle,
                           int flagBit, int action) {
        LinearLayout row = cardRow(context);
        row.addView(rowLabelBlock(context, title, subtitle),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView btn = actionButton(context, "关", COLOR_BG_BTN, null);
        final boolean[] current = {false};
        btn.setOnClickListener(v -> submit(action, current[0] ? 0 : 1, 0));
        mToggleBindings.add(flags -> {
            boolean on = (flags & flagBit) != 0;
            current[0] = on;
            btn.setText(on ? "开" : "关");
            btn.setBackground(pillDrawable(
                    on ? COLOR_BG_ACCENT : COLOR_BG_BTN,
                    on ? COLOR_BG_ACCENT : COLOR_BORDER,
                    dp(8)));
        });
        mGameplayViews.add(btn);
        row.addView(btn);
        return row;
    }

    private View gridActionButton(Context context, String label, int action,
                                  int arg0, int arg1, boolean leftItem) {
        TextView btn = actionButton(context, label, COLOR_BG_BTN, v -> submit(action, arg0, arg1));
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mGameplayViews.add(btn);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (leftItem) lp.rightMargin = dp(6);
        btn.setLayoutParams(lp);
        return btn;
    }

    private TextView actionButton(Context context, String label, int bgColor,
                                  OnClickListener listener) {
        TextView btn = new TextView(context);
        btn.setText(label);
        btn.setTextColor(COLOR_TEXT);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(12), dp(7), dp(12), dp(7));
        btn.setBackground(pillDrawable(bgColor, COLOR_BORDER, dp(8)));
        if (listener != null) {
            btn.setOnClickListener(listener);
        }
        return btn;
    }

    private TextView text(Context context, String value, int sp, int color, boolean bold) {
        TextView tv = new TextView(context);
        tv.setText(value);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private GradientDrawable pillDrawable(int fillColor, int strokeColor, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setStroke(Math.max(1, dp(1)), strokeColor);
        d.setCornerRadius(radiusPx);
        return d;
    }

    private void submit(int action, int arg0, int arg1) {
        int res;
        try {
            res = LibertyActivity.nativeTrainerSubmit(action, arg0, arg1);
        } catch (UnsatisfiedLinkError e) {
            mStatusView.setTextColor(COLOR_ERROR);
            mStatusView.setText("原生修改器符号未加载");
            return;
        }
        mPendingResultHint = res;
        mPendingHintUntilMs = System.currentTimeMillis() + 2500;
        refreshState();
    }

    private void refreshState() {
        int[] state;
        try {
            state = LibertyActivity.nativeTrainerState();
        } catch (UnsatisfiedLinkError e) {
            return;
        }
        if (state == null || state.length < 13) return;

        int code = state[0];
        int flags = state[1];
        int episode = state[2];
        int hp = state[3];
        int maxHp = state[4];
        int armor = state[5];
        int maxArmor = state[6];
        int wanted = state[7];
        int money = state[8];
        int hour = state[9];
        int minute = state[10];
        int weather = state[11];

        for (ToggleBinding binding : mToggleBindings) {
            binding.update(flags);
        }

        boolean network = (flags & FLAG_NETWORK_ACTIVE) != 0 || code == RESULT_NETWORK;
        boolean worldReady = (flags & FLAG_WORLD_READY) != 0;
        boolean inVehicle = (flags & FLAG_IN_VEHICLE) != 0;

        for (View v : mGameplayViews) {
            v.setEnabled(!network);
            v.setAlpha(network ? 0.45f : 1.0f);
        }

        String epName = episodeName(episode);
        if (network) {
            mTelemetryView.setTextColor(COLOR_ERROR);
            mTelemetryView.setText(epName + " · 检测到联机会话，修改器已自动禁用");
        } else if (!worldReady) {
            mTelemetryView.setTextColor(COLOR_MUTED);
            mTelemetryView.setText(epName + " · 等待进入单机可操控状态");
        } else {
            mTelemetryView.setTextColor(COLOR_MUTED);
            StringBuilder sb = new StringBuilder(epName);
            if (hp >= 0 && maxHp > 0) sb.append(" · HP ").append(hp).append('/').append(maxHp);
            if (armor >= 0) sb.append(" · 护甲 ").append(armor);
            if (money >= 0) sb.append(" · $").append(money);
            if (wanted >= 0) sb.append(" · 通缉 ").append(wanted).append("★");
            if (hour >= 0 && minute >= 0) {
                sb.append(String.format(Locale.US, " · %02d:%02d", hour, minute));
            }
            if (weather >= 0 && weather < WEATHER_NAMES.length) {
                sb.append(" · ").append(WEATHER_NAMES[weather]);
            }
            mTelemetryView.setText(sb.toString());
        }

        mSettingsSummaryView.setText(String.format(Locale.US,
                "章节：%s | 世界：%s | 载具：%s\n"
                        + "无敌：%s | 永不通缉：%s | 车无敌：%s | 冻结时间：%s\n"
                        + "护甲：%s/%s | 现金：$%s",
                epName,
                network ? "联机禁用" : (worldReady ? "单机就绪" : "加载/过场中"),
                inVehicle ? "驾驶/乘车中" : "步行",
                flagText(flags, FLAG_GOD_MODE),
                flagText(flags, FLAG_NEVER_WANTED),
                flagText(flags, FLAG_VEHICLE_GOD_MODE),
                flagText(flags, FLAG_FREEZE_TIME),
                armor >= 0 ? String.valueOf(armor) : "-",
                maxArmor > 0 ? String.valueOf(maxArmor) : "-",
                money >= 0 ? String.valueOf(money) : "-"));

        int effectiveCode = code;
        if (code == RESULT_IDLE && System.currentTimeMillis() < mPendingHintUntilMs) {
            effectiveCode = mPendingResultHint;
        }
        updateStatusBanner(effectiveCode, network);
    }

    private void updateStatusBanner(int code, boolean network) {
        if (network || code == RESULT_NETWORK) {
            mStatusView.setTextColor(COLOR_ERROR);
            mStatusView.setText("联机模式已自动禁用内置修改器");
            return;
        }
        switch (code) {
            case RESULT_WAITING:
                mStatusView.setTextColor(COLOR_WARN);
                mStatusView.setText("正在执行原生请求…");
                break;
            case RESULT_SUCCESS:
                mStatusView.setTextColor(0xFF3FB950);
                mStatusView.setText("操作已生效");
                break;
            case RESULT_UNAVAILABLE:
                mStatusView.setTextColor(COLOR_WARN);
                mStatusView.setText("当前过场/加载/暂停状态下不可用");
                break;
            case RESULT_NO_VEHICLE:
                mStatusView.setTextColor(COLOR_WARN);
                mStatusView.setText("请先进入一辆载具后再试");
                break;
            case RESULT_NO_WAYPOINT:
                mStatusView.setTextColor(COLOR_WARN);
                mStatusView.setText("未检测到地图导航标记点（Waypoint）");
                break;
            case RESULT_MODEL_UNSUPPORTED:
                mStatusView.setTextColor(COLOR_WARN);
                mStatusView.setText("当前章节/镜像不支持该车型");
                break;
            case RESULT_SPAWN_FAILED:
            case RESULT_UNVERIFIED:
                mStatusView.setTextColor(COLOR_ERROR);
                mStatusView.setText("操作未能完成或原生调用未通过校验");
                break;
            case RESULT_BUSY:
                mStatusView.setTextColor(COLOR_WARN);
                mStatusView.setText("上一条异步操作尚未结束，请稍候");
                break;
            case RESULT_EXPIRED:
                mStatusView.setTextColor(COLOR_WARN);
                mStatusView.setText("请求超时，请在自由行动状态下重试");
                break;
            case RESULT_IDLE:
            default:
                mStatusView.setTextColor(COLOR_MUTED);
                mStatusView.setText("单机修改器就绪（菜单打开时已拦截游戏触控）");
                break;
        }
    }

    private static String episodeName(int episode) {
        switch (episode) {
            case 0:
                return "GTA IV";
            case 1:
                return "TLAD";
            case 2:
                return "TBoGT";
            default:
                return "未加载章节";
        }
    }

    private static String flagText(int flags, int bit) {
        return (flags & bit) != 0 ? "开" : "关";
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }
}

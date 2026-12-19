package com.libertyrecomp;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

/** Pause-menu shortcut to the native touch-controls.ini preferences. */
final class TouchSessionPanel {
    private static native boolean nativeAvailable();
    private static native int[] nativeRead();
    private static native boolean nativeApply(int[] values, boolean edit);

    private final Activity activity;
    private final boolean zh;
    private final Button shortcut;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = this::refresh;
    private AlertDialog dialog;

    private String tr(String cn, String en) { return zh ? cn : en; }
    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    TouchSessionPanel(Activity activity, boolean zh) {
        this.activity = activity;
        this.zh = zh;
        shortcut = new Button(activity);
        shortcut.setText(tr("触控", "Touch"));
        shortcut.setTextSize(14);
        shortcut.setAllCaps(false);
        shortcut.setTextColor(Color.WHITE);
        shortcut.setPadding(0, 0, 0, 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(0xdd121a24);
        bg.setStroke(dp(1), 0x99ffffff);
        shortcut.setBackground(bg);
        shortcut.setVisibility(View.GONE);
        shortcut.setOnClickListener(v -> show());
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(58), dp(48),
                Gravity.END | Gravity.CENTER_VERTICAL);
        lp.setMarginEnd(dp(6));
        activity.addContentView(shortcut, lp);
    }

    void setRunning(boolean running) {
        handler.removeCallbacks(refresh);
        if (running) handler.post(refresh);
        else {
            shortcut.setVisibility(View.GONE);
            if (dialog != null) dialog.dismiss();
        }
    }

    private void refresh() {
        boolean visible = dialog == null && activity.hasWindowFocus() && nativeAvailable();
        shortcut.setVisibility(visible ? View.VISIBLE : View.GONE);
        handler.postDelayed(refresh, 400);
    }

    private void show() {
        int[] values = nativeRead();
        if (values == null || dialog != null) return;
        shortcut.setVisibility(View.GONE);
        ScrollView scroll = new ScrollView(activity);
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(22), dp(12), dp(22), dp(12));
        scroll.addView(form);
        TextView tip = new TextView(activity);
        tip.setText(tr("调整布局的基础值。镜头速度还会乘以启动器中的灵敏度。瞄准默认 35%。编辑布局时选中单个按键再点透明度可单独调节。",
                "Camera speeds are multiplied by the launcher settings. Aiming defaults to 35%. In the editor, tap a button then Opacity for per-button opacity."));
        form.addView(tip);
        String[] names = {tr("按键大小", "Button size"), tr("整体不透明度", "Global opacity"),
                tr("步行镜头", "On foot"), tr("瞄准镜头", "Aiming"), tr("载具镜头", "Vehicle"),
                tr("飞行镜头", "Flight")};
        int[] min = {65, 20, 10, 5, 10, 10};
        int[] max = {180, 100, 300, 150, 300, 300};
        SeekBar[] bars = new SeekBar[min.length];
        for (int i = 0; i < bars.length; i++) {
            final int idx = i;
            TextView label = new TextView(activity);
            label.setPadding(0, dp(10), 0, 0);
            form.addView(label);
            SeekBar bar = bars[i] = new SeekBar(activity);
            bar.setMin(min[i]);
            bar.setMax(max[i]);
            bar.setProgress(values[i]);
            bar.setContentDescription(names[i]);
            label.setText(names[i] + "   " + values[i] + "%");
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                public void onProgressChanged(SeekBar b, int progress, boolean fromUser) {
                    values[idx] = progress;
                    label.setText(names[idx] + "   " + progress + "%");
                }
                public void onStartTrackingTouch(SeekBar b) {}
                public void onStopTrackingTouch(SeekBar b) {}
            });
            form.addView(bar, LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        }
        TextView stickTitle = new TextView(activity);
        stickTitle.setPadding(0, dp(10), 0, dp(2));
        stickTitle.setText(tr("移动摇杆模式", "Movement stick mode"));
        form.addView(stickTitle);
        RadioGroup stickGroup = new RadioGroup(activity);
        stickGroup.setOrientation(RadioGroup.HORIZONTAL);
        String[] stickLabels = {tr("固定", "Fixed"), tr("浮动", "Floating"), tr("隐形", "Invisible")};
        int curStick = values.length > 7 ? Math.max(0, Math.min(2, values[7])) : 1;
        for (int m = 0; m < stickLabels.length; m++) {
            RadioButton rb = new RadioButton(activity);
            rb.setId(700 + m);
            rb.setText(stickLabels[m]);
            rb.setPadding(0, 0, dp(12), 0);
            stickGroup.addView(rb);
        }
        stickGroup.check(700 + curStick);
        stickGroup.setOnCheckedChangeListener((g, checkedId) -> {
            int mode = checkedId - 700;
            if (mode >= 0 && mode <= 2 && values.length > 7) values[7] = mode;
        });
        form.addView(stickGroup);

        int[] toggleIndices = {6, 8, 9};
        String[] toggleNames = {tr("左右镜像", "Mirror controls"),
                tr("反转镜头纵轴", "Invert camera Y"),
                tr("长按锁定瞄准（0.45 秒）", "Long-press aim lock (0.45s)")};
        for (int i = 0; i < toggleIndices.length; i++) {
            final int idx = toggleIndices[i];
            if (idx >= values.length) continue;
            CheckBox box = new CheckBox(activity);
            box.setText(toggleNames[i]);
            box.setChecked(values[idx] != 0);
            box.setOnCheckedChangeListener((b, checked) -> values[idx] = checked ? 1 : 0);
            form.addView(box);
        }
        Button reset = new Button(activity);
        reset.setText(tr("恢复滑杆默认值", "Reset sliders"));
        reset.setOnClickListener(v -> {
            int[] defaults = {100, 65, 100, 35, 100, 100};
            for (int i = 0; i < bars.length; i++) bars[i].setProgress(defaults[i]);
        });
        form.addView(reset);
        dialog = new AlertDialog.Builder(activity)
                .setTitle(tr("触控调节", "Touch settings"))
                .setView(scroll)
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton(tr("保存并编辑布局", "Save & edit"), (d, w) -> apply(values, true))
                .setPositiveButton(tr("保存", "Save"), (d, w) -> apply(values, false))
                .setOnDismissListener(d -> dialog = null).show();
    }

    private void apply(int[] values, boolean edit) {
        if (!nativeApply(values, edit)) {
            Toast.makeText(activity, tr("未能保存，请在暂停菜单重试。",
                    "Could not save. Try again from the pause menu."), Toast.LENGTH_SHORT).show();
        }
    }
}

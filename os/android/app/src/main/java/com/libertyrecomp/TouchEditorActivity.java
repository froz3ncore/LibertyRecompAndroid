package com.libertyrecomp;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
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
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Full-screen mobile-game-style drag-and-drop touch layout editor.
 * Directly reads/writes files/LibertyRecomp/liberty_touch_layout.txt using
 * the exact 737-unit geometry of liberty_touch_overlay.cpp.
 */
public final class TouchEditorActivity extends Activity {
    public static final String EXTRA_CONTEXT = "context";

    private static final int REQUEST_IMPORT = 740;
    private static final int REQUEST_EXPORT = 741;

    static final class Entry {
        float dx = 0f;
        float dy = 0f;
        float scale = 1f;
        boolean hidden = false;
        float opacity = 1f;

        Entry copy() {
            Entry e = new Entry();
            e.dx = dx;
            e.dy = dy;
            e.scale = scale;
            e.hidden = hidden;
            e.opacity = opacity;
            return e;
        }
    }

    private final Map<String, Entry> entries = new TreeMap<>();
    private final ArrayDeque<Map<String, Entry>> undoStack = new ArrayDeque<>();
    private final ArrayDeque<Map<String, Entry>> redoStack = new ArrayDeque<>();

    private File dataRoot;
    private JSONArray contexts;
    private int contextIndex = 0;
    private boolean zh;

    private float globalScale = 1f;
    private float cameraScale = 1f;
    private float globalOpacity = 1f;
    private float cameraOpacity = 1f;
    private boolean iconOutline = true;
    private boolean buttonHints = true;
    private boolean showLabels = false;
    private boolean swipeCamera = true;

    private boolean gridEnabled = true;
    private boolean snapEnabled = true;
    private boolean guidesEnabled = true;
    private int gridStep = 20;

    private boolean dirty = false;
    private boolean collapsed = false;
    private String selectedKey = null;
    private float panelFracX = 0.34f;
    private float panelFracY = 0.04f;

    private FrameLayout rootView;
    private EditorCanvas canvas;
    private LinearLayout panel;
    private ScrollView toolsScroll;
    private LinearLayout selectionBox;
    private TextView contextLabel;
    private TextView selectedTitle;
    private TextView sizeLabel;
    private TextView opacityLabel;
    private SeekBar sizeBar;
    private SeekBar opacityBar;
    private CheckBox hiddenBox;
    private Button collapseBtn;
    private Button undoBtn;
    private Button redoBtn;
    private boolean updatingControls = false;

    private String tr(String cn, String en) {
        return zh ? cn : en;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static float clampFinite(float v, float min, float max, float fallback) {
        if (!Float.isFinite(v)) return fallback;
        return Math.max(min, Math.min(max, v));
    }

    private File layoutFile() {
        return new File(new File(dataRoot, "LibertyRecomp"), "liberty_touch_layout.txt");
    }

    private Entry entryOf(String key) {
        Entry e = entries.get(key);
        if (e == null) {
            e = new Entry();
            entries.put(key, e);
        }
        return e;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        zh = "zh".equals(Locale.getDefault().getLanguage());
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        hideSystemBars();

        dataRoot = getExternalFilesDir(null);
        if (dataRoot == null) dataRoot = getFilesDir();

        try {
            contexts = loadDefaultsAsset();
        } catch (Exception e) {
            Toast.makeText(this, tr("无法加载按键模板：", "Cannot load touch defaults: ")
                    + e.getMessage(), Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        loadArgsPreviewSettings();
        loadLayoutFile(layoutFile());

        int initialCtx = savedInstanceState != null
                ? savedInstanceState.getInt("ctx", 0)
                : getIntent().getIntExtra(EXTRA_CONTEXT, 0);
        contextIndex = Math.max(0, Math.min(contexts.length() - 1, initialCtx));

        if (savedInstanceState != null) {
            dirty = savedInstanceState.getBoolean("dirty", false);
            collapsed = savedInstanceState.getBoolean("collapsed", false);
            selectedKey = savedInstanceState.getString("selected");
            gridEnabled = savedInstanceState.getBoolean("grid", true);
            snapEnabled = savedInstanceState.getBoolean("snap", true);
            guidesEnabled = savedInstanceState.getBoolean("guides", true);
            panelFracX = clampFinite(savedInstanceState.getFloat("px", 0.34f), 0f, 1f, 0.34f);
            panelFracY = clampFinite(savedInstanceState.getFloat("py", 0.04f), 0f, 1f, 0.04f);
        }

        rootView = new FrameLayout(this);
        rootView.setBackgroundColor(0xFF0A0F16);

        canvas = new EditorCanvas();
        rootView.addView(canvas, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        buildToolbar();
        rootView.addView(panel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));

        setContentView(rootView);

        rootView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int maxW = Math.max(dp(260), Math.min(dp(360), Math.round(rootView.getWidth() * 0.35f)));
            int panelW = Math.min(Math.max(1, rootView.getWidth() - dp(16)), maxW);
            if (panel.getLayoutParams().width != panelW) {
                panel.getLayoutParams().width = panelW;
                panel.requestLayout();
            }
            positionPanel();
            canvas.invalidate();
        });
        panel.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> positionPanel());
        updateSelectionUi();
        updateHistoryUi();
    }

    private JSONArray loadDefaultsAsset() throws Exception {
        try (InputStream in = getAssets().open("liberty-touch-defaults.json")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return new JSONArray(out.toString("UTF-8"));
        }
    }

    private void loadArgsPreviewSettings() {
        File args = new File(dataRoot, "args.txt");
        if (!args.isFile()) return;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new FileInputStream(args), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String t = line.trim();
                if (!t.startsWith("--")) continue;
                int eq = t.indexOf('=');
                if (eq <= 2) continue;
                String k = t.substring(2, eq).trim();
                String v = t.substring(eq + 1).trim();
                try {
                    switch (k) {
                        case "gta4_touch_gamepad_scale":
                            globalScale = clampFinite(Float.parseFloat(v), 0.5f, 2.0f, 1f);
                            break;
                        case "gta4_touch_gamepad_opacity":
                            globalOpacity = clampFinite(Float.parseFloat(v), 0.1f, 1.6f, 1f);
                            break;
                        case "gta4_touch_camera_scale":
                            cameraScale = clampFinite(Float.parseFloat(v), 0.5f, 2.0f, 1f);
                            break;
                        case "gta4_touch_camera_opacity":
                            cameraOpacity = clampFinite(Float.parseFloat(v), 0.1f, 1.6f, 1f);
                            break;
                        case "gta4_touch_icon_outline":
                            iconOutline = !"false".equalsIgnoreCase(v);
                            break;
                        case "gta4_touch_button_hints":
                            buttonHints = !"false".equalsIgnoreCase(v);
                            break;
                        case "gta4_touch_labels":
                            showLabels = "true".equalsIgnoreCase(v);
                            break;
                        case "gta4_touch_camera":
                            swipeCamera = !"stick".equalsIgnoreCase(v);
                            break;
                        default:
                            break;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        } catch (IOException ignored) {
        }
    }

    private void loadLayoutFile(File file) {
        entries.clear();
        if (!file.isFile()) return;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            parseLayoutStream(br, entries);
        } catch (IOException ignored) {
        }
    }

    private static int parseLayoutStream(BufferedReader br, Map<String, Entry> target) throws IOException {
        int loaded = 0;
        String line;
        while ((line = br.readLine()) != null) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            String[] parts = t.split("\\s+");
            if (parts.length < 3 || parts[0].length() >= 96 || !parts[0].contains("/")) continue;
            try {
                float dx = clampFinite(Float.parseFloat(parts[1]), -2000f, 2000f, 0f);
                float dy = clampFinite(Float.parseFloat(parts[2]), -800f, 800f, 0f);
                Entry e = new Entry();
                e.dx = dx;
                e.dy = dy;
                if (parts.length >= 5) {
                    e.scale = clampFinite(Float.parseFloat(parts[3]), 0.35f, 4.0f, 1f);
                    e.hidden = Integer.parseInt(parts[4]) != 0;
                }
                if (parts.length >= 6) {
                    e.opacity = clampFinite(Float.parseFloat(parts[5]), 0.0f, 1.0f, 1f);
                }
                target.put(parts[0], e);
                loaded++;
            } catch (NumberFormatException ignored) {
            }
        }
        return loaded;
    }

    private void writeLayoutToStream(OutputStream os) throws IOException {
        try (OutputStreamWriter w = new OutputStreamWriter(os, StandardCharsets.UTF_8)) {
            w.write("# Liberty touch layout: screen/control dx dy scale hidden opacity\n");
            for (Map.Entry<String, Entry> item : entries.entrySet()) {
                Entry e = item.getValue();
                if (Math.abs(e.dx) < 0.01f && Math.abs(e.dy) < 0.01f
                        && Math.abs(e.scale - 1f) < 0.005f && !e.hidden
                        && Math.abs(e.opacity - 1f) < 0.005f) {
                    continue;
                }
                w.write(String.format(Locale.US, "%s %.2f %.2f %.3f %d %.3f\n",
                        item.getKey(), e.dx, e.dy, e.scale, e.hidden ? 1 : 0, e.opacity));
            }
            w.flush();
        }
    }

    private void saveLayoutAndFinish() {
        File target = layoutFile();
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            Toast.makeText(this, tr("无法创建保存目录。", "Cannot create layout directory."),
                    Toast.LENGTH_LONG).show();
            return;
        }
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            writeLayoutToStream(fos);
            if (!tmp.renameTo(target)) {
                // Fallback direct write on filesystems where rename over existing fails.
                try (FileOutputStream direct = new FileOutputStream(target)) {
                    writeLayoutToStream(direct);
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            dirty = false;
            setResult(RESULT_OK);
            Toast.makeText(this, tr("自定义按键布局已保存。", "Custom touch layout saved."),
                    Toast.LENGTH_SHORT).show();
            finish();
        } catch (IOException e) {
            Toast.makeText(this, tr("保存失败：", "Save failed: ") + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    private GradientDrawable pillBg(int fill, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private Button styledBtn(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(dp(32));
        b.setPadding(dp(8), dp(2), dp(8), dp(2));
        b.setTextColor(primary ? 0xFF101216 : 0xFFECEAE4);
        b.setBackground(pillBg(primary ? 0xFFE5BD68 : 0xFF283240,
                primary ? 0xFFF7D994 : 0xFF3E4C5E, 8));
        return b;
    }

    private void buildToolbar() {
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(pillBg(0xEB141A22, 0xFF3B485A, 12));

        // Draggable header strip
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(10), dp(4), dp(6), dp(4));
        header.setBackground(pillBg(0xFF1E2733, 0, 12));

        TextView title = new TextView(this);
        title.setText(tr("☰ 自定义按键布局", "☰ Touch Layout Editor"));
        title.setTextColor(0xFFF3EFE6);
        title.setTextSize(13);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        header.addView(title, new LinearLayout.LayoutParams(0, dp(32), 1f));
        title.setGravity(Gravity.CENTER_VERTICAL);
        enablePanelDrag(title);

        collapseBtn = styledBtn(collapsed ? "+" : "−", false);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(34), dp(30));
        iconLp.leftMargin = dp(4);
        header.addView(collapseBtn, iconLp);

        Button saveHeader = styledBtn(tr("保存", "Save"), true);
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(30));
        saveLp.leftMargin = dp(4);
        header.addView(saveHeader, saveLp);
        saveHeader.setOnClickListener(v -> saveLayoutAndFinish());

        Button closeBtn = styledBtn("✕", false);
        header.addView(closeBtn, iconLp);
        closeBtn.setOnClickListener(v -> onBackPressed());

        panel.addView(header);

        toolsScroll = new ScrollView(this) {
            @Override
            protected void onMeasure(int wSpec, int hSpec) {
                int avail = rootView.getHeight() > 0
                        ? rootView.getHeight()
                        : getResources().getDisplayMetrics().heightPixels;
                int limit = Math.max(dp(64), avail - dp(80));
                if (MeasureSpec.getMode(hSpec) != MeasureSpec.UNSPECIFIED) {
                    limit = Math.min(limit, MeasureSpec.getSize(hSpec));
                }
                super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
            }
        };
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(10), dp(6), dp(10), dp(10));

        // Context switcher: < 步行 >
        LinearLayout ctxRow = new LinearLayout(this);
        ctxRow.setOrientation(LinearLayout.HORIZONTAL);
        ctxRow.setGravity(Gravity.CENTER_VERTICAL);
        Button prevCtx = styledBtn("◀", false);
        Button nextCtx = styledBtn("▶", false);
        contextLabel = new TextView(this);
        contextLabel.setGravity(Gravity.CENTER);
        contextLabel.setTextColor(0xFFE5BD68);
        contextLabel.setTextSize(13);
        contextLabel.setTypeface(Typeface.DEFAULT_BOLD);
        contextLabel.setOnClickListener(v -> showContextPicker());
        ctxRow.addView(prevCtx, new LinearLayout.LayoutParams(dp(38), dp(32)));
        ctxRow.addView(contextLabel, new LinearLayout.LayoutParams(0, dp(32), 1f));
        ctxRow.addView(nextCtx, new LinearLayout.LayoutParams(dp(38), dp(32)));
        prevCtx.setOnClickListener(v -> switchContext((contextIndex + contexts.length() - 1) % contexts.length()));
        nextCtx.setOnClickListener(v -> switchContext((contextIndex + 1) % contexts.length()));
        body.addView(ctxRow);
        refreshContextLabel();

        TextView tip = new TextView(this);
        tip.setText(tr("拖动按键自由摆放；拖动标题栏可移开此面板；点击按键可调大小/透明度。",
                "Drag buttons anywhere; drag the title bar to move this panel; tap a button to resize."));
        tip.setTextColor(0xFFA7B3C2);
        tip.setTextSize(11);
        tip.setPadding(0, dp(4), 0, dp(4));
        body.addView(tip);

        // Selected control tools
        selectionBox = new LinearLayout(this);
        selectionBox.setOrientation(LinearLayout.VERTICAL);
        selectionBox.setPadding(dp(8), dp(6), dp(8), dp(6));
        selectionBox.setBackground(pillBg(0xFF1A222D, 0xFF334152, 8));

        selectedTitle = new TextView(this);
        selectedTitle.setTextColor(0xFFFFFFFF);
        selectedTitle.setTextSize(12);
        selectedTitle.setTypeface(Typeface.DEFAULT_BOLD);
        selectionBox.addView(selectedTitle);

        // Size slider
        sizeLabel = new TextView(this);
        sizeLabel.setTextColor(0xFFD5DCE5);
        sizeLabel.setTextSize(11);
        sizeLabel.setPadding(0, dp(4), 0, 0);
        selectionBox.addView(sizeLabel);
        sizeBar = new SeekBar(this);
        sizeBar.setMax(165); // 0.35 .. 2.00 (step 0.01)
        sizeBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int p, boolean fromUser) {
                if (updatingControls || !fromUser || selectedKey == null) return;
                Entry e = entryOf(selectedKey);
                e.scale = clampFinite(0.35f + p * 0.01f, 0.35f, 2.0f, 1f);
                dirty = true;
                sizeLabel.setText(String.format(Locale.US, tr("按键大小：%d%%", "Size: %d%%"),
                        Math.round(e.scale * 100f)));
                canvas.invalidate();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { pushUndo(); }
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        selectionBox.addView(sizeBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(30)));

        // Opacity slider
        opacityLabel = new TextView(this);
        opacityLabel.setTextColor(0xFFD5DCE5);
        opacityLabel.setTextSize(11);
        opacityLabel.setPadding(0, dp(2), 0, 0);
        selectionBox.addView(opacityLabel);
        opacityBar = new SeekBar(this);
        opacityBar.setMax(90); // 10% .. 100%
        opacityBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int p, boolean fromUser) {
                if (updatingControls || !fromUser || selectedKey == null) return;
                Entry e = entryOf(selectedKey);
                e.opacity = clampFinite(0.10f + p * 0.01f, 0.10f, 1.0f, 1f);
                dirty = true;
                opacityLabel.setText(String.format(Locale.US, tr("不透明度：%d%%", "Opacity: %d%%"),
                        Math.round(e.opacity * 100f)));
                canvas.invalidate();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { pushUndo(); }
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        selectionBox.addView(opacityBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(30)));

        // Fine nudge row
        LinearLayout nudgeRow = new LinearLayout(this);
        nudgeRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] arrows = {"←", "↑", "↓", "→"};
        int[][] deltas = {{-6, 0}, {0, -6}, {0, 6}, {6, 0}};
        for (int i = 0; i < 4; i++) {
            final int dx = deltas[i][0];
            final int dy = deltas[i][1];
            Button nb = styledBtn(arrows[i], false);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(30), 1f);
            if (i > 0) lp.leftMargin = dp(4);
            nudgeRow.addView(nb, lp);
            nb.setOnClickListener(v -> nudgeSelected(dx, dy));
        }
        LinearLayout.LayoutParams nudgeLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        nudgeLp.topMargin = dp(4);
        selectionBox.addView(nudgeRow, nudgeLp);

        // Hidden toggle + Reset this button
        LinearLayout selActions = new LinearLayout(this);
        selActions.setOrientation(LinearLayout.HORIZONTAL);
        selActions.setGravity(Gravity.CENTER_VERTICAL);
        hiddenBox = new CheckBox(this);
        hiddenBox.setText(tr("隐藏此键", "Hide"));
        hiddenBox.setTextColor(0xFFECEAE4);
        hiddenBox.setTextSize(12);
        hiddenBox.setOnCheckedChangeListener((b, on) -> {
            if (updatingControls || selectedKey == null) return;
            pushUndo();
            entryOf(selectedKey).hidden = on;
            dirty = true;
            canvas.invalidate();
        });
        selActions.addView(hiddenBox, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button resetOne = styledBtn(tr("恢复默认", "Reset"), false);
        resetOne.setOnClickListener(v -> {
            if (selectedKey == null) return;
            pushUndo();
            entries.remove(selectedKey);
            dirty = true;
            updateSelectionUi();
            canvas.invalidate();
        });
        selActions.addView(resetOne, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)));
        selectionBox.addView(selActions);

        body.addView(selectionBox);

        // Grid / Snap / Guides toggles
        LinearLayout aidsRow = new LinearLayout(this);
        aidsRow.setOrientation(LinearLayout.HORIZONTAL);
        CheckBox gridBox = new CheckBox(this);
        gridBox.setText(tr("网格", "Grid"));
        gridBox.setTextColor(0xFFD5DCE5);
        gridBox.setTextSize(11);
        gridBox.setChecked(gridEnabled);
        gridBox.setOnCheckedChangeListener((b, on) -> {
            gridEnabled = on;
            canvas.invalidate();
        });
        CheckBox snapBox = new CheckBox(this);
        snapBox.setText(tr("吸附", "Snap"));
        snapBox.setTextColor(0xFFD5DCE5);
        snapBox.setTextSize(11);
        snapBox.setChecked(snapEnabled);
        snapBox.setOnCheckedChangeListener((b, on) -> snapEnabled = on);
        CheckBox guideBox = new CheckBox(this);
        guideBox.setText(tr("对齐线", "Guides"));
        guideBox.setTextColor(0xFFD5DCE5);
        guideBox.setTextSize(11);
        guideBox.setChecked(guidesEnabled);
        guideBox.setOnCheckedChangeListener((b, on) -> {
            guidesEnabled = on;
            canvas.invalidate();
        });
        aidsRow.addView(gridBox);
        aidsRow.addView(snapBox);
        aidsRow.addView(guideBox);
        LinearLayout.LayoutParams aidsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        aidsLp.topMargin = dp(4);
        body.addView(aidsRow, aidsLp);

        // History & IO row
        LinearLayout histRow = new LinearLayout(this);
        histRow.setOrientation(LinearLayout.HORIZONTAL);
        undoBtn = styledBtn(tr("撤销", "Undo"), false);
        redoBtn = styledBtn(tr("重做", "Redo"), false);
        Button exportBtn = styledBtn(tr("导出", "Export"), false);
        Button importBtn = styledBtn(tr("导入", "Import"), false);
        Button[] rowBtns = {undoBtn, redoBtn, exportBtn, importBtn};
        for (int i = 0; i < rowBtns.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(32), 1f);
            if (i > 0) lp.leftMargin = dp(4);
            histRow.addView(rowBtns[i], lp);
        }
        undoBtn.setOnClickListener(v -> applyHistory(false));
        redoBtn.setOnClickListener(v -> applyHistory(true));
        exportBtn.setOnClickListener(v -> pickLayoutFile(true));
        importBtn.setOnClickListener(v -> pickLayoutFile(false));
        LinearLayout.LayoutParams histLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        histLp.topMargin = dp(4);
        body.addView(histRow, histLp);

        // Reset scene / Reset all row
        LinearLayout resetRow = new LinearLayout(this);
        resetRow.setOrientation(LinearLayout.HORIZONTAL);
        Button resetCtx = styledBtn(tr("重置本场景", "Reset scene"), false);
        Button resetAll = styledBtn(tr("重置全部", "Reset all"), false);
        LinearLayout.LayoutParams r1 = new LinearLayout.LayoutParams(0, dp(32), 1f);
        LinearLayout.LayoutParams r2 = new LinearLayout.LayoutParams(0, dp(32), 1f);
        r2.leftMargin = dp(6);
        resetRow.addView(resetCtx, r1);
        resetRow.addView(resetAll, r2);
        resetCtx.setOnClickListener(v -> {
            pushUndo();
            String prefix = currentContext().optString("id") + "/";
            entries.keySet().removeIf(k -> k.startsWith(prefix));
            dirty = true;
            selectedKey = null;
            canvas.cancelDrag();
            updateSelectionUi();
            canvas.invalidate();
        });
        resetAll.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle(tr("重置全部按键布局？", "Reset all scenes?"))
                .setMessage(tr("将恢复所有场景（步行/开车/摩托/手机/菜单等）的默认按键位置与大小。",
                        "Restore default positions and sizes for every scene."))
                .setNegativeButton(tr("取消", "Cancel"), null)
                .setPositiveButton(tr("重置", "Reset"), (d, w) -> {
                    pushUndo();
                    entries.clear();
                    dirty = true;
                    selectedKey = null;
                    canvas.cancelDrag();
                    updateSelectionUi();
                    canvas.invalidate();
                }).show());
        LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        resetLp.topMargin = dp(6);
        body.addView(resetRow, resetLp);

        toolsScroll.addView(body);
        toolsScroll.setVisibility(collapsed ? View.GONE : View.VISIBLE);
        panel.addView(toolsScroll);

        collapseBtn.setOnClickListener(v -> {
            collapsed = !collapsed;
            toolsScroll.setVisibility(collapsed ? View.GONE : View.VISIBLE);
            collapseBtn.setText(collapsed ? "+" : "−");
        });
    }

    private JSONObject currentContext() {
        return contexts.optJSONObject(contextIndex);
    }

    private String contextDisplayName(JSONObject ctx) {
        if (ctx == null) return "";
        String zhName = ctx.optString("name_zh");
        return (zh && !zhName.isEmpty()) ? zhName : ctx.optString("name");
    }

    private String controlDisplayName(JSONObject ctrl) {
        if (ctrl == null) return "";
        String zhName = ctrl.optString("label_zh");
        String base = (zh && !zhName.isEmpty()) ? zhName : ctrl.optString("label", ctrl.optString("id"));
        String hint = ctrl.optString("hint");
        return hint.isEmpty() ? base : (base + " (" + hint + ")");
    }

    private void refreshContextLabel() {
        if (contextLabel != null) {
            contextLabel.setText(contextDisplayName(currentContext()) + " ▾");
        }
    }

    private void switchContext(int index) {
        contextIndex = Math.max(0, Math.min(contexts.length() - 1, index));
        selectedKey = null;
        canvas.cancelDrag();
        refreshContextLabel();
        updateSelectionUi();
        canvas.invalidate();
    }

    private void showContextPicker() {
        String[] labels = new String[contexts.length()];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = contextDisplayName(contexts.optJSONObject(i));
        }
        new AlertDialog.Builder(this)
                .setTitle(tr("切换预览场景", "Select scene"))
                .setSingleChoiceItems(labels, contextIndex, (d, which) -> {
                    switchContext(which);
                    d.dismiss();
                })
                .show();
    }

    private void nudgeSelected(int screenDx, int screenDy) {
        if (selectedKey == null) return;
        JSONObject ctrl = findControlByKey(selectedKey);
        if (ctrl == null) return;
        pushUndo();
        Entry e = entryOf(selectedKey);
        float sign = "right".equals(ctrl.optString("anchor")) ? -1f : 1f;
        e.dx = clampFinite(e.dx + sign * screenDx, -2000f, 2000f, 0f);
        e.dy = clampFinite(e.dy + screenDy, -800f, 800f, 0f);
        dirty = true;
        canvas.invalidate();
    }

    private JSONObject findControlByKey(String key) {
        if (key == null) return null;
        JSONArray list = currentContext().optJSONArray("controls");
        if (list == null) return null;
        String ctxId = currentContext().optString("id");
        for (int i = 0; i < list.length(); i++) {
            JSONObject c = list.optJSONObject(i);
            if ((ctxId + "/" + c.optString("id")).equals(key)) return c;
        }
        return null;
    }

    private void updateSelectionUi() {
        JSONObject ctrl = findControlByKey(selectedKey);
        if (ctrl == null) {
            selectedKey = null;
            selectionBox.setVisibility(View.GONE);
            return;
        }
        selectionBox.setVisibility(View.VISIBLE);
        Entry e = entryOf(selectedKey);
        updatingControls = true;
        try {
            selectedTitle.setText(tr("已选：", "Selected: ") + controlDisplayName(ctrl));
            sizeLabel.setText(String.format(Locale.US, tr("按键大小：%d%%", "Size: %d%%"),
                    Math.round(e.scale * 100f)));
            sizeBar.setProgress(Math.max(0, Math.min(165, Math.round((e.scale - 0.35f) * 100f))));
            opacityLabel.setText(String.format(Locale.US, tr("不透明度：%d%%", "Opacity: %d%%"),
                    Math.round(e.opacity * 100f)));
            opacityBar.setProgress(Math.max(0, Math.min(90, Math.round((e.opacity - 0.10f) * 100f))));
            hiddenBox.setChecked(e.hidden);
        } finally {
            updatingControls = false;
        }
    }

    private Map<String, Entry> snapshotEntries() {
        Map<String, Entry> snap = new TreeMap<>();
        for (Map.Entry<String, Entry> item : entries.entrySet()) {
            snap.put(item.getKey(), item.getValue().copy());
        }
        return snap;
    }

    private void pushUndo() {
        undoStack.addLast(snapshotEntries());
        while (undoStack.size() > 50) undoStack.removeFirst();
        redoStack.clear();
        updateHistoryUi();
    }

    private void applyHistory(boolean redo) {
        ArrayDeque<Map<String, Entry>> src = redo ? redoStack : undoStack;
        ArrayDeque<Map<String, Entry>> dst = redo ? undoStack : redoStack;
        if (src.isEmpty()) return;
        dst.addLast(snapshotEntries());
        entries.clear();
        for (Map.Entry<String, Entry> item : src.removeLast().entrySet()) {
            entries.put(item.getKey(), item.getValue().copy());
        }
        dirty = true;
        canvas.cancelDrag();
        updateSelectionUi();
        updateHistoryUi();
        canvas.invalidate();
    }

    private void updateHistoryUi() {
        if (undoBtn != null) {
            undoBtn.setEnabled(!undoStack.isEmpty());
            undoBtn.setAlpha(undoStack.isEmpty() ? 0.4f : 1f);
        }
        if (redoBtn != null) {
            redoBtn.setEnabled(!redoStack.isEmpty());
            redoBtn.setAlpha(redoStack.isEmpty() ? 0.4f : 1f);
        }
    }

    private void pickLayoutFile(boolean export) {
        Intent intent = new Intent(export ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(export ? "text/plain" : "*/*");
        if (export) intent.putExtra(Intent.EXTRA_TITLE, "liberty-touch-layout.txt");
        try {
            startActivityForResult(intent, export ? REQUEST_EXPORT : REQUEST_IMPORT);
        } catch (Exception e) {
            Toast.makeText(this, tr("无法打开系统文件选择器。", "No file picker available."),
                    Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        try {
            if (requestCode == REQUEST_EXPORT) {
                try (OutputStream os = getContentResolver().openOutputStream(data.getData())) {
                    if (os == null) throw new IOException("Cannot open output stream");
                    writeLayoutToStream(os);
                }
                Toast.makeText(this, tr("布局已导出。", "Layout exported."), Toast.LENGTH_SHORT).show();
            } else if (requestCode == REQUEST_IMPORT) {
                Map<String, Entry> imported = new TreeMap<>();
                try (InputStream is = getContentResolver().openInputStream(data.getData())) {
                    if (is == null) throw new IOException("Cannot open input stream");
                    BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
                    int count = parseLayoutStream(br, imported);
                    if (count == 0) {
                        throw new IOException(tr("未找到有效的按键布局记录。", "No valid layout entries found."));
                    }
                }
                pushUndo();
                entries.putAll(imported);
                dirty = true;
                canvas.cancelDrag();
                updateSelectionUi();
                canvas.invalidate();
                Toast.makeText(this, tr("已导入按键布局，点击「保存」生效。",
                        "Imported layout. Tap Save to apply."), Toast.LENGTH_LONG).show();
            }
        } catch (IOException e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void positionPanel() {
        if (rootView == null || panel == null || rootView.getWidth() <= 0) return;
        float maxX = Math.max(dp(8), rootView.getWidth() - panel.getWidth() - dp(8));
        float maxY = Math.max(dp(8), rootView.getHeight() - panel.getHeight() - dp(8));
        panel.setX(Math.max(dp(8), Math.min(maxX, rootView.getWidth() * panelFracX)));
        panel.setY(Math.max(dp(8), Math.min(maxY, rootView.getHeight() * panelFracY)));
    }

    private void enablePanelDrag(View handle) {
        handle.setOnTouchListener(new View.OnTouchListener() {
            float downRawX, downRawY, startX, startY;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = e.getRawX();
                        downRawY = e.getRawY();
                        startX = panel.getX();
                        startY = panel.getY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (rootView.getWidth() > 0 && rootView.getHeight() > 0) {
                            panelFracX = (startX + e.getRawX() - downRawX) / rootView.getWidth();
                            panelFracY = (startY + e.getRawY() - downRawY) / rootView.getHeight();
                            positionPanel();
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        v.performClick();
                        return true;
                    default:
                        return true;
                }
            }
        });
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("ctx", contextIndex);
        out.putBoolean("dirty", dirty);
        out.putBoolean("collapsed", collapsed);
        out.putString("selected", selectedKey);
        out.putBoolean("grid", gridEnabled);
        out.putBoolean("snap", snapEnabled);
        out.putBoolean("guides", guidesEnabled);
        out.putFloat("px", panelFracX);
        out.putFloat("py", panelFracY);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (!dirty) {
            finish();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(tr("尚未保存布局修改", "Unsaved layout changes"))
                .setMessage(tr("离开前要保存刚才调整的按键布局吗？", "Save your touch layout changes before leaving?"))
                .setPositiveButton(tr("保存", "Save"), (d, w) -> saveLayoutAndFinish())
                .setNegativeButton(tr("放弃", "Discard"), (d, w) -> finish())
                .setNeutralButton(tr("继续编辑", "Keep editing"), null)
                .show();
    }

    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    private final class EditorCanvas extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dashPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcRect = new RectF();
        private final Path iconPath = new Path();

        private JSONObject dragging = null;
        private int activePointer = -1;
        private float lastX, lastY;
        private boolean moved = false;

        EditorCanvas() {
            super(TouchEditorActivity.this);
            dashPaint.setStyle(Paint.Style.STROKE);
            dashPaint.setPathEffect(new DashPathEffect(new float[]{dp(6), dp(4)}, 0));
        }

        private JSONArray controls() {
            JSONArray arr = currentContext().optJSONArray("controls");
            return arr != null ? arr : new JSONArray();
        }

        private String keyOf(JSONObject c) {
            return currentContext().optString("id") + "/" + c.optString("id");
        }

        private float unit() {
            return getHeight() / 737f;
        }

        private float controlRadius(JSONObject c) {
            float u = unit();
            Entry e = entries.get(keyOf(c));
            float s = e != null ? e.scale : 1f;
            float camMul = "camera".equals(c.optString("id")) ? cameraScale : 1f;
            float r = (float) c.optDouble("r", 36.0) * u * globalScale * camMul * s;
            return Math.min(Math.min(getWidth(), getHeight()) * 0.45f, Math.max(dp(12), r));
        }

        private float controlX(JSONObject c) {
            float u = unit();
            float r = controlRadius(c);
            Entry e = entries.get(keyOf(c));
            float dx = e != null ? e.dx : 0f;
            float val = ((float) c.optDouble("x", 0.0) + dx) * u;
            String anc = c.optString("anchor", "left");
            float px = "right".equals(anc)
                    ? getWidth() - val
                    : ("center".equals(anc) ? getWidth() * 0.5f + val : val);
            return Math.max(r, Math.min(getWidth() - r, px));
        }

        private float controlY(JSONObject c) {
            float u = unit();
            float r = controlRadius(c);
            Entry e = entries.get(keyOf(c));
            float dy = e != null ? e.dy : 0f;
            float py = ((float) c.optDouble("y", 0.0) + dy) * u;
            return Math.max(r, Math.min(getHeight() - r, py));
        }

        private boolean isVisibleInEditor(JSONObject c) {
            return !swipeCamera || !"camera".equals(c.optString("id"))
                    || "taxi".equals(currentContext().optString("id"));
        }

        private boolean showsMinimapGuide() {
            String id = currentContext().optString("id");
            return "on_foot".equals(id) || "driving".equals(id) || "bike".equals(id)
                    || "helicopter".equals(id) || "passenger".equals(id);
        }

        private int withAlpha(int argb, float factor) {
            int a = Math.max(0, Math.min(255, Math.round(Color.alpha(argb) * Math.max(0f, Math.min(1f, factor)))));
            return (argb & 0x00FFFFFF) | (a << 24);
        }

        @Override
        protected void onDraw(Canvas out) {
            super.onDraw(out);
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            out.drawColor(0xFF0A0F16);
            float u = unit();

            // Background grid & center crosshairs
            if (gridEnabled) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1f);
                paint.setColor(0x2258708C);
                float step = gridStep * u;
                if (step >= 4f) {
                    for (float x = step; x < w; x += step) out.drawLine(x, 0, x, h, paint);
                    for (float y = step; y < h; y += step) out.drawLine(0, y, w, y, paint);
                }
                paint.setColor(0x557A93B0);
                out.drawLine(w * 0.5f, 0, w * 0.5f, h, paint);
                out.drawLine(0, h * 0.5f, w, h * 0.5f, paint);
            }

            // Top-left minimap safe-zone guide so user avoids covering the radar
            if (showsMinimapGuide()) {
                float mx = 112f * u;
                float my = 112f * u;
                float mr = 86f * u;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0x20354A60);
                out.drawCircle(mx, my, mr, paint);
                dashPaint.setColor(0x708BA8C8);
                dashPaint.setStrokeWidth(dp(1.2f));
                out.drawCircle(mx, my, mr, dashPaint);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0x99A9C2DD);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setTextSize(Math.max(dp(10), 15f * u));
                out.drawText(tr("小地图区", "MINIMAP"), mx, my - (paint.ascent() + paint.descent()) * 0.5f, paint);
            }

            // Alignment guide lines while dragging
            if (guidesEnabled && dragging != null) {
                float[] g = findAlignmentGuides(dragging);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(1.2f));
                paint.setColor(0xFF55C9EB);
                if (Float.isFinite(g[0])) out.drawLine(g[0], 0, g[0], h, paint);
                if (Float.isFinite(g[1])) out.drawLine(0, g[1], w, g[1], paint);
            }

            JSONArray list = controls();
            for (int i = 0; i < list.length(); i++) {
                JSONObject c = list.optJSONObject(i);
                if (!isVisibleInEditor(c)) continue;
                String key = keyOf(c);
                Entry e = entries.get(key);
                boolean isHidden = e != null && e.hidden;
                boolean isSelected = key.equals(selectedKey);
                float cx = controlX(c);
                float cy = controlY(c);
                float r = controlRadius(c);
                boolean isStick = "stick".equals(c.optString("kind"));
                float itemOpacity = e != null ? e.opacity : 1f;
                float alpha = isHidden ? 0.30f : Math.max(0.25f, itemOpacity * globalOpacity);

                // Base disc
                paint.setStyle(Paint.Style.FILL);
                int discColor = ("shoot".equals(c.optString("id")) || "drive_by".equals(c.optString("id")))
                        ? 0x78381E12 : 0x6A151B24;
                paint.setColor(withAlpha(discColor, alpha));
                out.drawCircle(cx, cy, r, paint);

                // Outline ring
                if (iconOutline && !isStick) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(Math.max(1.5f, r * 0.03f));
                    int ringCol = ("shoot".equals(c.optString("id")) || "drive_by".equals(c.optString("id")))
                            ? 0xE6F29B4B : ("aim".equals(c.optString("id")) ? 0xE664C2F0 : 0xDBC8C8C8);
                    paint.setColor(withAlpha(ringCol, alpha));
                    out.drawCircle(cx, cy, r, paint);
                }

                // Stick grip or center label + simple glyph
                if (isStick) {
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(withAlpha(0xB8C6CDD6, alpha));
                    out.drawCircle(cx, cy, r * 0.30f, paint);
                    arcRect.set(cx - r * 0.42f, cy - r * 0.42f, cx + r * 0.42f, cy + r * 0.42f);
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(Math.max(2f, r * 0.06f));
                    for (int k = 0; k < 4; k++) {
                        out.drawArc(arcRect, k * 90 - 22, 44, false, paint);
                    }
                } else {
                    drawButtonSymbol(out, c, cx, cy, r, alpha);
                }

                // Xbox key hint below button
                if (buttonHints) {
                    String hint = c.optString("hint");
                    if (!hint.isEmpty()) {
                        paint.setStyle(Paint.Style.FILL);
                        paint.setTextAlign(Paint.Align.CENTER);
                        paint.setTypeface(Typeface.MONOSPACE);
                        paint.setTextSize(Math.max(dp(8), Math.min(r * 0.34f, 17f * u)));
                        paint.setColor(withAlpha(0xEEFFFFFF, alpha));
                        float ty = Math.min(cy + r + paint.getTextSize() * 1.05f, h - dp(4));
                        out.drawText(hint, cx, ty, paint);
                    }
                }

                // Selection or hidden halo
                if (isSelected) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(dp(2.2f));
                    paint.setColor(0xFFF6CF5C);
                    out.drawCircle(cx, cy, r * 1.12f, paint);
                } else if (isHidden) {
                    dashPaint.setColor(0xEEFF5C5C);
                    dashPaint.setStrokeWidth(dp(1.8f));
                    out.drawCircle(cx, cy, r * 1.10f, dashPaint);
                }
            }
        }

        private void drawButtonSymbol(Canvas out, JSONObject c, float cx, float cy, float r, float alpha) {
            String id = c.optString("id");
            paint.setStyle(Paint.Style.FILL);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTypeface(Typeface.DEFAULT_BOLD);

            // Crisp text label (Chinese in zh locale, short label otherwise) for instant clarity
            String text = zh ? c.optString("label_zh", c.optString("label")) : c.optString("label");
            if (text.length() > 4 && zh) {
                int slash = text.indexOf('/');
                if (slash > 0) text = text.substring(0, slash);
            }
            if (text.isEmpty()) text = id.toUpperCase(Locale.ROOT);

            // Draw subtle directional triangles for arrows
            if ("left".equals(id) || "steer_left".equals(id) || "weapon_prev".equals(id) || "prev_tab".equals(id)) {
                drawTri(out, cx, cy, r * 0.42f, 2, alpha);
                return;
            }
            if ("right".equals(id) || "steer_right".equals(id) || "weapon_next".equals(id) || "next_tab".equals(id)) {
                drawTri(out, cx, cy, r * 0.42f, 3, alpha);
                return;
            }
            if ("up".equals(id) || "zoom_in".equals(id)) {
                drawTri(out, cx, cy, r * 0.42f, 0, alpha);
                return;
            }
            if ("down".equals(id) || "zoom_out".equals(id)) {
                drawTri(out, cx, cy, r * 0.42f, 1, alpha);
                return;
            }

            float maxTextW = r * 1.55f;
            float size = Math.max(dp(9), Math.min(r * 0.56f, dp(18)));
            paint.setTextSize(size);
            float measured = paint.measureText(text);
            if (measured > maxTextW && measured > 0) {
                paint.setTextSize(Math.max(dp(8), size * (maxTextW / measured)));
            }
            int color = ("shoot".equals(id) || "drive_by".equals(id)) ? 0xFFFFBA6B
                    : ("aim".equals(id) ? 0xFF8CD8FF : 0xFFECECEC);
            paint.setColor(withAlpha(color, alpha));
            out.drawText(text, cx, cy - (paint.ascent() + paint.descent()) * 0.5f, paint);
        }

        private void drawTri(Canvas out, float cx, float cy, float s, int dir, float alpha) {
            iconPath.reset();
            if (dir == 0) { // up
                iconPath.moveTo(cx, cy - s);
                iconPath.lineTo(cx - s * 0.85f, cy + s * 0.65f);
                iconPath.lineTo(cx + s * 0.85f, cy + s * 0.65f);
            } else if (dir == 1) { // down
                iconPath.moveTo(cx, cy + s);
                iconPath.lineTo(cx - s * 0.85f, cy - s * 0.65f);
                iconPath.lineTo(cx + s * 0.85f, cy - s * 0.65f);
            } else if (dir == 2) { // left
                iconPath.moveTo(cx - s, cy);
                iconPath.lineTo(cx + s * 0.65f, cy - s * 0.85f);
                iconPath.lineTo(cx + s * 0.65f, cy + s * 0.85f);
            } else { // right
                iconPath.moveTo(cx + s, cy);
                iconPath.lineTo(cx - s * 0.65f, cy - s * 0.85f);
                iconPath.lineTo(cx - s * 0.65f, cy + s * 0.85f);
            }
            iconPath.close();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(withAlpha(0xFFE0E0E0, alpha));
            out.drawPath(iconPath, paint);
        }

        private float[] findAlignmentGuides(JSONObject target) {
            float px = controlX(target);
            float py = controlY(target);
            float tol = dp(8);
            float gx = Math.abs(px - getWidth() * 0.5f) <= tol ? getWidth() * 0.5f : Float.NaN;
            float gy = Math.abs(py - getHeight() * 0.5f) <= tol ? getHeight() * 0.5f : Float.NaN;
            String myKey = keyOf(target);
            JSONArray list = controls();
            for (int i = 0; i < list.length(); i++) {
                JSONObject other = list.optJSONObject(i);
                if (!isVisibleInEditor(other) || myKey.equals(keyOf(other))) continue;
                float ox = controlX(other);
                float oy = controlY(other);
                if (Math.abs(ox - px) <= tol && (!Float.isFinite(gx) || Math.abs(ox - px) < Math.abs(gx - px))) {
                    gx = ox;
                }
                if (Math.abs(oy - py) <= tol && (!Float.isFinite(gy) || Math.abs(oy - py) < Math.abs(gy - py))) {
                    gy = oy;
                }
            }
            return new float[]{gx, gy};
        }

        private void snapDraggedControl() {
            if (dragging == null || selectedKey == null || !snapEnabled || !moved || unit() <= 0) return;
            Entry e = entryOf(selectedKey);
            float u = unit();
            float step = gridStep * u;
            float px = controlX(dragging);
            float py = controlY(dragging);
            float tx = Math.round(px / step) * step;
            float ty = Math.round(py / step) * step;
            if (guidesEnabled) {
                float[] g = findAlignmentGuides(dragging);
                if (Float.isFinite(g[0]) && Math.abs(g[0] - px) <= Math.abs(tx - px)) tx = g[0];
                if (Float.isFinite(g[1]) && Math.abs(g[1] - py) <= Math.abs(ty - py)) ty = g[1];
            }
            float sign = "right".equals(dragging.optString("anchor")) ? -1f : 1f;
            float nx = clampFinite(e.dx + sign * (tx - px) / u, -2000f, 2000f, 0f);
            float ny = clampFinite(e.dy + (ty - py) / u, -800f, 800f, 0f);
            if (nx != e.dx || ny != e.dy) {
                e.dx = nx;
                e.dy = ny;
                dirty = true;
            }
        }

        void cancelDrag() {
            dragging = null;
            activePointer = -1;
            moved = false;
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                activePointer = event.getPointerId(0);
                float px = event.getX();
                float py = event.getY();
                dragging = null;
                moved = false;
                float best = Float.MAX_VALUE;
                JSONArray list = controls();
                for (int i = 0; i < list.length(); i++) {
                    JSONObject c = list.optJSONObject(i);
                    if (!isVisibleInEditor(c)) continue;
                    float cap = Math.max(controlRadius(c) * 1.25f, dp(24));
                    float score = (float) Math.hypot(px - controlX(c), py - controlY(c)) / cap;
                    if (score <= 1f && score < best) {
                        best = score;
                        dragging = c;
                    }
                }
                if (dragging != null) {
                    pushUndo();
                    selectedKey = keyOf(dragging);
                    updateSelectionUi();
                } else {
                    selectedKey = null;
                    updateSelectionUi();
                }
                lastX = px;
                lastY = py;
                invalidate();
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE && dragging != null && unit() > 0) {
                int idx = event.findPointerIndex(activePointer);
                if (idx < 0) {
                    cancelDrag();
                    return true;
                }
                float px = event.getX(idx);
                float py = event.getY(idx);
                float u = unit();
                Entry e = entryOf(selectedKey);
                float sign = "right".equals(dragging.optString("anchor")) ? -1f : 1f;
                float nx = clampFinite(e.dx + sign * (px - lastX) / u, -2000f, 2000f, 0f);
                float ny = clampFinite(e.dy + (py - lastY) / u, -800f, 800f, 0f);
                if (Math.abs(nx - e.dx) > 0.01f || Math.abs(ny - e.dy) > 0.01f) {
                    e.dx = nx;
                    e.dy = ny;
                    moved = true;
                    dirty = true;
                }
                lastX = px;
                lastY = py;
                invalidate();
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                    || (action == MotionEvent.ACTION_POINTER_UP
                    && event.getPointerId(event.getActionIndex()) == activePointer)) {
                if (action != MotionEvent.ACTION_CANCEL) {
                    snapDraggedControl();
                    performClick();
                }
                cancelDrag();
                invalidate();
                return true;
            }
            return true;
        }

        @Override
        public boolean performClick() {
            return super.performClick();
        }
    }
}

package com.libertyrecomp;

import android.app.AlertDialog;
import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Log;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class PostFxSettings {
    private static final String TAG = "LibertyPostFx";
    private static final String GRADE = "grade";
    private static final int MAX_BYTES = 128 * 1024;
    private static final ExecutorService WRITES = Executors.newSingleThreadExecutor();

    private record Filter(String id, String name, JSONArray parameters) {}

    private PostFxSettings() {}

    private static native byte[] nativeInspect(byte[] source, byte[] header);

    static File directory(Context context) {
        return new File(context.getFilesDir(), "postfx");
    }

    static void prepare(Context context) throws IOException {
        File directory = directory(context);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Could not create the FX directory.");
        }
        for (String name : new String[] {"grade.fx", "ReShade.fxh"}) {
            try (InputStream source = context.getAssets().open("postfx/" + name)) {
                File file = new File(directory, name);
                byte[] data = read(source);
                if (!file.isFile() || file.length() != data.length ||
                        !Arrays.equals(Files.readAllBytes(file.toPath()), data)) {
                    replace(file, data);
                }
            }
        }
    }

    private static byte[] read(InputStream stream) throws IOException {
        if (stream == null) throw new IOException("Could not read the FX file.");
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        for (int count; (count = stream.read(chunk)) != -1;) {
            if (data.size() + count > MAX_BYTES) throw new IOException("FX file exceeds 128 KiB.");
            data.write(chunk, 0, count);
        }
        return data.toByteArray();
    }

    private static void replace(File file, byte[] data) throws IOException {
        File temp = File.createTempFile(".postfx-", ".tmp", file.getParentFile());
        try {
            try (FileOutputStream stream = new FileOutputStream(temp)) {
                stream.write(data);
                stream.getFD().sync();
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }

    private static Properties load(File directory) throws IOException {
        Properties settings = new Properties();
        File path = new File(directory, "settings.conf");
        if (path.isFile()) {
            if (path.length() > MAX_BYTES) throw new IOException("FX settings exceed 128 KiB.");
            try (InputStream stream = Files.newInputStream(path.toPath())) {
                settings.load(stream);
            }
        }
        return settings;
    }

    private static synchronized void save(File directory, String key, String value) throws IOException {
        try (RandomAccessFile lockFile = new RandomAccessFile(new File(directory, "settings.lock"), "rw");
             var lock = lockFile.getChannel().lock()) {
            Properties settings = load(directory);
            settings.setProperty(key, value);
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            settings.store(data, null);
            if (data.size() > MAX_BYTES) throw new IOException("FX settings exceed 128 KiB.");
            replace(new File(directory, "settings.conf"), data.toByteArray());
        }
    }

    private static JSONObject inspect(File directory, byte[] source) throws IOException, JSONException {
        try {
            System.loadLibrary("liberty_fx");
        } catch (LinkageError error) {
            throw new IOException("The FX compiler library could not be loaded.", error);
        }
        byte[] header = Files.readAllBytes(new File(directory, "ReShade.fxh").toPath());
        byte[] result = nativeInspect(source, header);
        if (result == null) throw new IOException("The FX compiler returned no result.");
        JSONObject metadata = new JSONObject(new String(result, StandardCharsets.UTF_8));
        if (metadata.has("error")) throw new IOException(metadata.getString("error"));
        return metadata;
    }

    static String importFilter(Context context, Uri uri) throws IOException, JSONException {
        String name = uri.getLastPathSegment();
        try (var cursor = context.getContentResolver().query(
                uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) name = cursor.getString(0);
        }
        if (name == null || !name.toLowerCase(Locale.ROOT).endsWith(".fx")) {
            throw new IOException("Choose a .fx file.");
        }
        prepare(context);
        File directory = directory(context);
        File[] existing = directory.listFiles((dir, entry) -> entry.matches("[0-9a-f]{32}\\.json"));
        if (existing != null && existing.length >= 32) throw new IOException("The FX library is full.");
        byte[] source;
        try (InputStream stream = context.getContentResolver().openInputStream(uri)) {
            source = read(stream);
        }
        JSONObject metadata = inspect(directory, source);
        String id = UUID.randomUUID().toString().replace("-", "");
        String label = name.substring(0, name.length() - 3).trim();
        if (label.isEmpty()) label = name;
        metadata.put("name", label);
        File shader = new File(directory, id + ".fx");
        File info = new File(directory, id + ".json");
        replace(shader, source);
        try {
            replace(info, metadata.toString().getBytes(StandardCharsets.UTF_8));
            save(directory, "effect", id);
        } catch (IOException error) {
            Files.deleteIfExists(info.toPath());
            Files.deleteIfExists(shader.toPath());
            throw error;
        }
        return label;
    }

    private static ArrayList<Filter> filters(File directory, boolean chinese)
            throws IOException, JSONException {
        ArrayList<Filter> filters = new ArrayList<>();
        File grade = new File(directory, GRADE + ".fx");
        JSONObject builtin = inspect(directory, Files.readAllBytes(grade.toPath()));
        filters.add(new Filter(GRADE, chinese ? "内置调色" : "Built-in color grade",
                builtin.getJSONArray("parameters")));
        File[] imported = directory.listFiles((dir, name) -> name.matches("[0-9a-f]{32}\\.json"));
        if (imported == null) return filters;
        Arrays.sort(imported, Comparator.comparing(File::getName));
        for (File metadata : imported) {
            String id = metadata.getName().substring(0, 32);
            if (!new File(directory, id + ".fx").isFile()) continue;
            try {
                JSONObject filter = new JSONObject(
                        new String(Files.readAllBytes(metadata.toPath()), StandardCharsets.UTF_8));
                filters.add(new Filter(id, filter.getString("name"), filter.getJSONArray("parameters")));
            } catch (IOException | JSONException error) {
                Log.w(TAG, "Could not read " + id, error);
            }
        }
        return filters;
    }

    static void show(Context context, boolean chinese, Runnable importFile) {
        try {
            loadPanel(context, chinese).show(importFile);
        } catch (IOException | JSONException error) {
            new AlertDialog.Builder(context).setTitle(chinese ? "FX 滤镜" : "FX filters")
                    .setMessage(error.getMessage()).setPositiveButton(android.R.string.ok, null).show();
        }
    }

    static View inlineControls(Context context) {
        try {
            return loadPanel(context, true).controls();
        } catch (IOException | JSONException error) {
            TextView message = new TextView(context);
            message.setText(error.getMessage());
            return message;
        }
    }

    private static Panel loadPanel(Context context, boolean chinese) throws IOException, JSONException {
        prepare(context);
        File directory = directory(context);
        return new Panel(context, directory, filters(directory, chinese), load(directory), chinese);
    }

    private static final class Panel {
        private final Context context;
        private final File directory;
        private final ArrayList<Filter> filters;
        private final Properties settings;
        private final boolean chinese;
        private final Handler main = new Handler(Looper.getMainLooper());
        private String selected;

        Panel(Context context, File directory, ArrayList<Filter> filters, Properties settings,
              boolean chinese) {
            this.context = context;
            this.directory = directory;
            this.filters = filters;
            this.settings = settings;
            this.chinese = chinese;
        }

        private String tr(String zh, String en) {
            return chinese ? zh : en;
        }

        private void update(String key, String value) {
            settings.setProperty(key, value);
            WRITES.execute(() -> {
                try {
                    save(directory, key, value);
                } catch (IOException error) {
                    Log.e(TAG, "Could not save FX settings", error);
                    main.post(() -> Toast.makeText(context,
                            tr("滤镜设置保存失败", "Could not save FX settings"),
                            Toast.LENGTH_SHORT).show());
                }
            });
        }

        private LinearLayout controls() {
            LinearLayout content = column();
            CheckBox enabled = new CheckBox(context);
            enabled.setText(tr("启用 FX 滤镜", "Enable FX filter"));
            enabled.setChecked("1".equals(settings.getProperty("enabled")));
            content.addView(enabled);
            Spinner chooser = new Spinner(context, Spinner.MODE_DROPDOWN);
            ArrayList<String> labels = new ArrayList<>();
            int index = 0;
            for (Filter filter : filters) {
                if (filter.id.equals(settings.getProperty("effect", GRADE))) index = labels.size();
                labels.add(filter.name);
            }
            var adapter = new ArrayAdapter<>(context, android.R.layout.simple_spinner_item, labels);
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            chooser.setAdapter(adapter);
            chooser.setSelection(index);
            content.addView(chooser);
            LinearLayout controls = column();
            content.addView(controls);
            Filter initial = filters.get(index);
            selected = initial.id;
            parameters(controls, initial);
            if (enabled.isChecked() && !selected.equals(settings.getProperty("effect"))) {
                update("effect", selected);
            }
            enabled.setOnCheckedChangeListener((view, checked) -> {
                if (checked && !selected.equals(settings.getProperty("effect"))) update("effect", selected);
                update("enabled", checked ? "1" : "0");
            });
            chooser.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
                @Override
                public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                    Filter filter = filters.get(position);
                    if (filter.id.equals(selected)) return;
                    selected = filter.id;
                    update("effect", selected);
                    parameters(controls, filter);
                }

                @Override
                public void onNothingSelected(android.widget.AdapterView<?> parent) {}
            });
            return content;
        }

        private void show(Runnable importFile) {
            ScrollView scroll = new ScrollView(context);
            LinearLayout content = controls();
            int padding = Math.round(22 * context.getResources().getDisplayMetrics().density);
            content.setPadding(padding, 0, padding, padding / 2);
            scroll.addView(content);
            AlertDialog.Builder dialog = new AlertDialog.Builder(context)
                    .setTitle(tr("FX 滤镜", "FX filters"))
                    .setView(scroll)
                    .setPositiveButton(tr("完成", "Done"), null);
            if (importFile != null) {
                dialog.setNeutralButton(tr("导入 .fx", "Import .fx"), (d, which) -> importFile.run());
            }
            dialog.show();
        }

        private LinearLayout column() {
            LinearLayout view = new LinearLayout(context);
            view.setOrientation(LinearLayout.VERTICAL);
            return view;
        }

        private String label(Filter filter, JSONObject parameter) {
            String label = parameter.optString("label");
            if (!chinese || !GRADE.equals(filter.id)) return label;
            return switch (label) {
                case "Contrast" -> "对比度";
                case "Saturation" -> "饱和度";
                case "Exposure" -> "曝光";
                default -> label;
            };
        }

        private void parameters(LinearLayout view, Filter filter) {
            view.removeAllViews();
            for (int i = 0; i < filter.parameters.length(); i++) {
                JSONObject parameter = filter.parameters.optJSONObject(i);
                if (parameter == null) continue;
                String key = filter.id + "." + parameter.optString("id");
                float initial = (float) parameter.optDouble("initial", 0);
                float value = initial;
                try {
                    value = Float.parseFloat(settings.getProperty(key, Float.toString(initial)));
                } catch (NumberFormatException ignored) {}
                if (!Float.isFinite(value)) value = initial;
                if (parameter.optInt("type") == 2) {
                    CheckBox box = new CheckBox(context);
                    box.setText(label(filter, parameter));
                    box.setChecked(value >= 0.5f);
                    box.setOnCheckedChangeListener((button, checked) -> update(key, checked ? "1" : "0"));
                    view.addView(box);
                    continue;
                }
                slider(view, key, label(filter, parameter), value, parameter);
            }
        }

        private void slider(LinearLayout view, String key, String label, float value, JSONObject parameter) {
            float min = (float) parameter.optDouble("min", 0);
            float max = (float) parameter.optDouble("max", 1);
            float step = (float) parameter.optDouble("step", 0.01);
            int count = Math.max(1, Math.min(1000, (int) Math.ceil((max - min) / step)));
            boolean integer = parameter.optInt("type") == 1;
            SeekBar seek = new SeekBar(context);
            seek.setContentDescription(label);
            seek.setMax(count);
            seek.setProgress(Math.max(0, Math.min(count, Math.round(count * (value - min) / (max - min)))));
            TextView title = new TextView(context);
            title.setText(sliderLabel(label, value, integer));
            view.addView(title);
            view.addView(seek);
            seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                private String pending;
                private final Runnable flush = () -> {
                    if (pending == null) return;
                    update(key, pending);
                    pending = null;
                };

                @Override
                public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                    if (!fromUser) return;
                    float raw = min + (max - min) * progress / count;
                    float next = progress == count ? max : Math.min(max, min + Math.round((raw - min) / step) * step);
                    if (integer) next = Math.round(next);
                    title.setText(sliderLabel(label, next, integer));
                    if (pending == null) main.postDelayed(flush, 60);
                    pending = Float.toString(next);
                }

                @Override
                public void onStartTrackingTouch(SeekBar bar) {}

                @Override
                public void onStopTrackingTouch(SeekBar bar) {
                    main.removeCallbacks(flush);
                    flush.run();
                }
            });
        }

        private String sliderLabel(String label, float value, boolean integer) {
            return label + "  " + (integer ? Integer.toString(Math.round(value))
                    : String.format(Locale.ROOT, "%.3f", value));
        }
    }
}

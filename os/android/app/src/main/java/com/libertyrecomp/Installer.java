package com.libertyrecomp;

import android.Manifest;
import android.app.Activity;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.PackageInfo;
import android.content.res.AssetManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.Settings;
import android.system.Os;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * The game installer for the launcher: the same native code as the in-game
 * installer (libliberty_install.so, gta4-recomp/src/android/android_install_jni.cpp),
 * one installation per process at a time, plus what the launcher needs around
 * it - file permissions and turning picked documents into file paths.
 */
final class Installer {

    private static final String TAG = "LibertyInstall";

    /** A base-game source check: whether it is supported and what was found. */
    static final class Inspection {
        final boolean supported;
        final String summary;
        final String diagnostics;

        Inspection(boolean supported, String summary, String diagnostics) {
            this.supported = supported;
            this.summary = summary;
            this.diagnostics = diagnostics;
        }
    }

    /** Universal inspection result for base ISO, TU8, TLAD, TBoGT, archives, or GOD chunks. */
    static final class SourceCheck {
        final String role;
        final String container;
        final boolean supported;
        final long sizeBytes;
        final String summary;
        final String diagnostics;

        SourceCheck(String role, String container, boolean supported, long sizeBytes,
                    String summary, String diagnostics) {
            this.role = role;
            this.container = container;
            this.supported = supported;
            this.sizeBytes = sizeBytes;
            this.summary = summary;
            this.diagnostics = diagnostics;
        }
    }

    /** Installed status of the base game and optional episodes. */
    static final class InstallSummary {
        final boolean gameReady;
        final String gameReason;
        final boolean tladReady;
        final boolean tbogtReady;

        InstallSummary(boolean gameReady, String gameReason, boolean tladReady, boolean tbogtReady) {
            this.gameReady = gameReady;
            this.gameReason = gameReason;
            this.tladReady = tladReady;
            this.tbogtReady = tbogtReady;
        }
    }

    private static final String BUNDLED_UPDATE_ASSET_DIR = "bundled_update";
    private static boolean sLoaded;
    private static String sLoadError;

    /** The running or last installation of this process. */
    private static Thread sThread;
    private static volatile boolean sRunning;
    private static volatile String sResult;

    private Installer() {}

    static native String nativeInspect(String path);
    static native String nativeInspectAny(String path);
    static native String nativeInstallState(String gameRoot);
    static native String nativeInstallSummary(String installRoot);
    static native String nativeInstall(String game, String update, String tlad, String tbogt,
                                       String installRoot);
    static native long[] nativeProgress();
    static native void nativeCancel();

    /**
     * Loads the native installer and points it at the title resources (the
     * RPF key) copied out of the APK. False when it cannot be used; see
     * {@link #loadError()}.
     */
    static synchronized boolean load(Context context) {
        if (sLoaded) return true;
        try {
            File resources = LibertyActivity.syncResources(context);
            Os.setenv("REX_RESOURCES_DIR", resources.getAbsolutePath(), true);
            System.loadLibrary("liberty_install");
            sLoaded = true;
        } catch (Throwable e) {
            sLoadError = e.getMessage();
            Log.e(TAG, "native installer unavailable", e);
        }
        return sLoaded;
    }

    static String loadError() {
        return sLoadError;
    }

    /** The folder the game is installed into (files/LibertyRecomp). */
    static File installRoot(File dataRoot) {
        return new File(dataRoot, "LibertyRecomp");
    }

    /** Null when the installed game can start, otherwise why not. */
    static String installState(File dataRoot) {
        String reason = nativeInstallState(new File(installRoot(dataRoot), "game").getAbsolutePath());
        return reason == null || reason.isEmpty() ? null : reason;
    }

    static InstallSummary installSummary(File dataRoot) {
        try {
            JSONObject json = new JSONObject(
                    nativeInstallSummary(installRoot(dataRoot).getAbsolutePath()));
            return new InstallSummary(
                    json.optBoolean("gameReady"),
                    json.optString("gameReason"),
                    json.optBoolean("tladReady"),
                    json.optBoolean("tbogtReady"));
        } catch (Exception e) {
            String reason = installState(dataRoot);
            File dlcDir = new File(installRoot(dataRoot), "dlc");
            return new InstallSummary(reason == null, reason != null ? reason : "",
                    new File(dlcDir, "TLAD/setup2.xml").isFile(),
                    new File(dlcDir, "TBOGT/setup2.xml").isFile());
        }
    }

    static Inspection inspect(String path) {
        try {
            JSONObject json = new JSONObject(nativeInspect(path));
            return new Inspection(json.optBoolean("supported"), json.optString("summary"),
                    json.optString("diagnostics"));
        } catch (Exception e) {
            return new Inspection(false, "The source could not be checked: " + e.getMessage(), "");
        }
    }

    static SourceCheck inspectAny(String path) {
        try {
            JSONObject json = new JSONObject(nativeInspectAny(path));
            return new SourceCheck(
                    json.optString("role", "invalid"),
                    json.optString("container", ""),
                    json.optBoolean("supported", false),
                    json.optLong("sizeBytes", 0),
                    json.optString("summary", ""),
                    json.optString("diagnostics", ""));
        } catch (UnsatisfiedLinkError e) {
            Inspection fallback = inspect(path);
            return new SourceCheck(fallback.supported ? "base" : "invalid", "",
                    fallback.supported, 0, fallback.summary, fallback.diagnostics);
        } catch (Exception e) {
            return new SourceCheck("invalid", "", false, 0,
                    "The source could not be checked: " + e.getMessage(), "");
        }
    }

    /**
     * Extracts an optional Title Update bundled in {@code assets/bundled_update/}
     * into app-private files dir so local test builds only need base ISO + DLCs.
     */
    static synchronized File syncBundledUpdate(Context context) {
        try {
            AssetManager assets = context.getAssets();
            String[] names = assets.list(BUNDLED_UPDATE_ASSET_DIR);
            if (names == null || names.length == 0) return null;
            String chosen = null;
            for (String n : names) {
                if (n != null && !n.startsWith(".")) {
                    chosen = n;
                    break;
                }
            }
            if (chosen == null) return null;
            File dir = new File(context.getFilesDir(), BUNDLED_UPDATE_ASSET_DIR);
            if (!dir.isDirectory() && !dir.mkdirs()) return null;
            File out = new File(dir, chosen);
            File stampFile = new File(dir, ".stamp");
            String stamp = "local";
            try {
                PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
                stamp = info.getLongVersionCode() + ":" + info.lastUpdateTime + ":" + chosen;
            } catch (Exception ignored) {
            }
            if (out.isFile() && out.length() > 0 && stampFile.isFile()) {
                byte[] existing = java.nio.file.Files.readAllBytes(stampFile.toPath());
                if (stamp.equals(new String(existing, StandardCharsets.UTF_8).trim())) {
                    return out;
                }
            }
            try (InputStream in = assets.open(BUNDLED_UPDATE_ASSET_DIR + "/" + chosen);
                 OutputStream fos = new FileOutputStream(out)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            }
            try (OutputStream fos = new FileOutputStream(stampFile)) {
                fos.write(stamp.getBytes(StandardCharsets.UTF_8));
            }
            return out;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "syncBundledUpdate skipped", e);
            return null;
        }
    }

    // -------------------------------------------------------------- the job

    static synchronized boolean start(String game, String update, String tlad, String tbogt,
                                      File dataRoot) {
        if (sRunning) return false;
        sRunning = true;
        sResult = null;
        File root = installRoot(dataRoot);
        //noinspection ResultOfMethodCallIgnored
        root.mkdirs();
        sThread = new Thread(() -> {
            String error;
            try {
                error = nativeInstall(nz(game), nz(update), nz(tlad), nz(tbogt),
                        root.getAbsolutePath());
            } catch (Throwable e) {
                error = "The installer stopped: " + e.getMessage();
            }
            sResult = error == null ? "" : error;
            sRunning = false;
        }, "GameInstall");
        sThread.start();
        return true;
    }

    static boolean running() {
        return sRunning;
    }

    /** Null while nothing finished; "" after a success; the error otherwise. */
    static String takeResult() {
        String result = sResult;
        sResult = null;
        return result;
    }

    static long[] progress() {
        return sLoaded ? nativeProgress() : new long[] {0, 0};
    }

    static void cancel() {
        if (sLoaded) nativeCancel();
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    // ----------------------------------------------------------- permissions

    /** Whether files outside the app's own folder can be opened by path. */
    static boolean hasFileAccess(Context context) {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** Opens the system screen (or prompt) that grants {@link #hasFileAccess}. */
    static void requestFileAccess(Activity activity, int requestCode) {
        if (Build.VERSION.SDK_INT >= 30) {
            Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + activity.getPackageName()));
            try {
                activity.startActivity(intent);
            } catch (Exception e) {
                activity.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        } else {
            activity.requestPermissions(new String[] {Manifest.permission.READ_EXTERNAL_STORAGE},
                    requestCode);
        }
    }

    // ------------------------------------------------------- documents → paths

    /**
     * The file path behind a document picked in the system file picker, or
     * null when it has none (cloud storage). The installer reads sources by
     * path, which works for the device storage and SD cards once
     * {@link #hasFileAccess} holds.
     */
    static String pathFromUri(Context context, Uri uri) {
        if (uri == null) return null;
        if ("file".equals(uri.getScheme())) return uri.getPath();
        try {
            if (DocumentsContract.isDocumentUri(context, uri)) {
                String authority = uri.getAuthority();
                String id = DocumentsContract.getDocumentId(uri);
                if ("com.android.externalstorage.documents".equals(authority)) {
                    int colon = id.indexOf(':');
                    String volume = colon < 0 ? id : id.substring(0, colon);
                    String relative = colon < 0 ? "" : id.substring(colon + 1);
                    File base = "primary".equalsIgnoreCase(volume)
                            ? Environment.getExternalStorageDirectory()
                            : new File("/storage/" + volume);
                    return new File(base, relative).getAbsolutePath();
                }
                if ("com.android.providers.downloads.documents".equals(authority)) {
                    if (id.startsWith("raw:")) return id.substring(4);
                    if (id.startsWith("msf:")) {
                        return dataColumn(context, ContentUris.withAppendedId(
                                MediaStore.Files.getContentUri("external"),
                                Long.parseLong(id.substring(4))));
                    }
                    try {
                        String path = dataColumn(context, ContentUris.withAppendedId(
                                Uri.parse("content://downloads/public_downloads"), Long.parseLong(id)));
                        if (path != null) return path;
                    } catch (NumberFormatException ignored) {
                    }
                }
                if ("com.android.providers.media.documents".equals(authority)) {
                    int colon = id.indexOf(':');
                    if (colon > 0) {
                        return dataColumn(context, ContentUris.withAppendedId(
                                MediaStore.Files.getContentUri("external"),
                                Long.parseLong(id.substring(colon + 1))));
                    }
                }
            }
            String dataPath = dataColumn(context, uri);
            if (dataPath != null) return dataPath;
            String rawPath = uri.getPath();
            if (rawPath != null) {
                for (String prefix : new String[] {"/root", "/external_files"}) {
                    if (rawPath.startsWith(prefix + "/")) {
                        String candidate = rawPath.substring(prefix.length());
                        if (new File(candidate).exists()) return candidate;
                    }
                }
                if (rawPath.startsWith("/storage/") && new File(rawPath).exists()) return rawPath;
            }
            return null;
        } catch (Exception e) {
            Log.w(TAG, "no path for " + uri, e);
            return null;
        }
    }

    /** Resolves an ACTION_OPEN_DOCUMENT_TREE URI into a directory path, or null. */
    static String pathFromTreeUri(Uri treeUri) {
        if (treeUri == null) return null;
        try {
            String id = DocumentsContract.getTreeDocumentId(treeUri);
            if (id == null) return null;
            if (id.startsWith("raw:")) return id.substring(4);
            int colon = id.indexOf(':');
            String volume = colon < 0 ? id : id.substring(0, colon);
            String relative = colon < 0 ? "" : id.substring(colon + 1);
            File base = "primary".equalsIgnoreCase(volume)
                    ? Environment.getExternalStorageDirectory()
                    : new File("/storage/" + volume);
            File resolved = relative.isEmpty() ? base : new File(base, relative);
            return resolved.isDirectory() ? resolved.getAbsolutePath() : null;
        } catch (Exception e) {
            Log.w(TAG, "no folder path for " + treeUri, e);
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static String dataColumn(Context context, Uri uri) {
        try (Cursor cursor = context.getContentResolver().query(uri,
                new String[] {MediaStore.MediaColumns.DATA}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                return cursor.getString(0);
            }
        } catch (Exception ignored) {
        }
        return null;
    }
}

package com.libertyrecomp;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Inspects, exports, and imports GTA IV (Title ID 0x545407F2) Xbox 360 saved
 * game packages under {@code files/LibertyRecomp/saves/<XUID>/545407F2/}.
 *
 * <p>Exports bundle ONLY saved game slot data, {@code __thumbnail.png}, and
 * {@code Headers/00000001/<slot>.header} (with account XUID zeroed out in the
 * exported header). Profile settings, achievements, and launcher configs are
 * never exported.</p>
 */
final class SaveManager {

    private static final String TAG = "LibertySave";

    static final int TITLE_ID_GTA4 = 0x545407F2;
    static final int CONTENT_TYPE_SAVED_GAME = 1;
    static final String TITLE_DIR = "545407F2";
    static final String SAVES_TYPE_DIR = "00000001";
    static final String HEADERS_DIR = "Headers";
    static final String THUMBNAIL_NAME = "__thumbnail.png";
    static final String SHARED_XUID = "0000000000000000";
    private static final String IDENTITY_NAME = "liberty_live_identity.bin";
    private static final byte[] IDENTITY_MAGIC = {'L', 'B', 'R', 'L', 'I', 'V', 'E', 0};
    private static final int IDENTITY_V1_SIZE = 88;

    // XCONTENT_AGGREGATE_DATA layout (verified from content_manager.h + types.h):
    //   +0x000 (4)   be<uint32_t> device_id
    //   +0x004 (4)   be<uint32_t> content_type
    //   +0x008 (256) display_name_raw (UTF-16BE)
    //   +0x108 (42)  file_name_raw (ASCII, NUL-padded)
    //   +0x132 (2)   padding[2]
    //   +0x134 (4)   alignment padding for be<uint64_t>
    //   +0x138 (8)   be<uint64_t> xuid
    //   +0x140 (4)   be<uint32_t> title_id
    //   +0x144 (4)   trailing padding -> size 0x148 (328 bytes)
    static final int HEADER_SIZE = 0x148;
    static final int OFF_DEVICE_ID = 0x000;
    static final int OFF_CONTENT_TYPE = 0x004;
    static final int OFF_DISPLAY_NAME = 0x008;
    static final int LEN_DISPLAY_NAME_BYTES = 256;
    static final int OFF_FILE_NAME = 0x108;
    static final int LEN_FILE_NAME_BYTES = 42;
    static final int OFF_PADDING = 0x132;
    static final int OFF_XUID = 0x138;
    static final int OFF_TITLE_ID = 0x140;

    private static final String MANIFEST_NAME = "liberty_save_manifest.json";
    private static final long MAX_ZIP_BYTES = 64L * 1024 * 1024;
    private static final long MAX_ENTRY_BYTES = 16L * 1024 * 1024;
    private static final int MAX_ZIP_ENTRIES = 256;
    private static final Pattern XUID_PATTERN = Pattern.compile("^[0-9A-Fa-f]{16}$");
    private static final Pattern SAVE_SLOT_PATTERN = Pattern.compile("SGTA4(?:0[0-9]|1[0-2])");
    private static final Pattern SLOT_NAME_PATTERN = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]{0,41}");
    private static final Pattern SLOT_PATH_PATTERN = Pattern.compile(
            "(?i)^(?:[0-9a-f]{16}/)?(?:545407f2/)?(?:LibertySave/)?00000001/([^/]+)/([^/]+)$");
    private static final Pattern HEADER_PATH_PATTERN = Pattern.compile(
            "(?i)^(?:[0-9a-f]{16}/)?(?:545407f2/)?(?:LibertySave/)?Headers/00000001/([^/]+)\\.header$");
    private static final Pattern SHORT_SLOT_PATTERN = Pattern.compile("^([^/]+)/([^/]+)$");

    private SaveManager() {}

    static final class ParsedHeader {
        final int deviceId;
        final int contentType;
        final String displayName;
        final String fileName;
        final long xuid;
        final int titleId;

        ParsedHeader(int deviceId, int contentType, String displayName, String fileName,
                     long xuid, int titleId) {
            this.deviceId = deviceId;
            this.contentType = contentType;
            this.displayName = displayName;
            this.fileName = fileName;
            this.xuid = xuid;
            this.titleId = titleId;
        }
    }

    static final class SaveSlotInfo {
        final String xuid;
        final String slotName;
        final String displayName;
        final String episodeTag;
        final long payloadBytes;
        final long modifiedMs;
        final boolean hasHeader;
        final boolean hasThumbnail;
        final File slotDir;
        final File payloadFile;
        final File thumbnailFile;
        final File headerFile;

        SaveSlotInfo(String xuid, String slotName, String displayName, String episodeTag,
                     long payloadBytes, long modifiedMs, boolean hasHeader, boolean hasThumbnail,
                     File slotDir, File payloadFile, File thumbnailFile, File headerFile) {
            this.xuid = xuid;
            this.slotName = slotName;
            this.displayName = displayName;
            this.episodeTag = episodeTag;
            this.payloadBytes = payloadBytes;
            this.modifiedMs = modifiedMs;
            this.hasHeader = hasHeader;
            this.hasThumbnail = hasThumbnail;
            this.slotDir = slotDir;
            this.payloadFile = payloadFile;
            this.thumbnailFile = thumbnailFile;
            this.headerFile = headerFile;
        }

        Bitmap loadThumbnail() {
            if (!hasThumbnail || thumbnailFile == null || !thumbnailFile.isFile()) return null;
            return BitmapFactory.decodeFile(thumbnailFile.getAbsolutePath());
        }
    }

    static final class ArchiveSlot {
        final String slotName;
        final byte[] payloadBytes;
        final byte[] headerBytes;
        final byte[] thumbnailBytes;
        final Map<String, byte[]> extraFiles;
        final ParsedHeader header;
        final String episodeTag;

        ArchiveSlot(String slotName, byte[] payloadBytes, byte[] headerBytes,
                    byte[] thumbnailBytes, Map<String, byte[]> extraFiles,
                    ParsedHeader header, String episodeTag) {
            this.slotName = slotName;
            this.payloadBytes = payloadBytes;
            this.headerBytes = headerBytes;
            this.thumbnailBytes = thumbnailBytes;
            this.extraFiles = extraFiles;
            this.header = header;
            this.episodeTag = episodeTag;
        }

        Bitmap decodeThumbnail() {
            if (thumbnailBytes == null || thumbnailBytes.length == 0) return null;
            return BitmapFactory.decodeByteArray(thumbnailBytes, 0, thumbnailBytes.length);
        }
    }

    static final class ImportPlan {
        final List<ArchiveSlot> slots;
        final String sourceType;

        ImportPlan(List<ArchiveSlot> slots, String sourceType) {
            this.slots = slots;
            this.sourceType = sourceType;
        }
    }

    static final class ImportOutcome {
        final int importedCount;
        final int backedUpCount;
        final String targetXuid;
        final File backupFile;

        ImportOutcome(int importedCount, int backedUpCount, String targetXuid, File backupFile) {
            this.importedCount = importedCount;
            this.backedUpCount = backedUpCount;
            this.targetXuid = targetXuid;
            this.backupFile = backupFile;
        }
    }

    static File savesRoot(File dataRoot) {
        return configuredRoot(dataRoot, "saved_game_root");
    }

    private static File defaultSavesRoot(File dataRoot) {
        return new File(dataRoot, "LibertyRecomp/saves");
    }

    private static File configuredRoot(File dataRoot, String key) {
        String prefix = "--" + key + "=";
        String value = "";
        for (String arg : LibertyActivity.readArguments(new File(dataRoot, "args.txt"))) {
            if (arg.startsWith(prefix)) value = arg.substring(prefix.length());
        }
        return value.isEmpty() ? defaultSavesRoot(dataRoot) : new File(value);
    }

    static File backupRoot(File dataRoot) {
        return new File(dataRoot, "LibertyRecomp/save_backups");
    }

    static File titleRoot(File dataRoot, String xuid) {
        return new File(new File(savesRoot(dataRoot), xuid), TITLE_DIR);
    }

    static List<String> listXuids(File dataRoot) {
        File root = savesRoot(dataRoot);
        File[] children = root.listFiles();
        List<String> out = new ArrayList<>();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory() && XUID_PATTERN.matcher(child.getName()).matches()) {
                    out.add(child.getName());
                }
            }
        }
        Collections.sort(out);
        return out;
    }

    /** Uses the same persisted profile as ReXGlue. A fresh install gets its XUID on first Play. */
    static String resolveTargetXuid(File dataRoot) {
        File identity = new File(configuredRoot(dataRoot, "user_data_root"), IDENTITY_NAME);
        if (identity.length() >= IDENTITY_V1_SIZE) {
            try (InputStream in = new FileInputStream(identity)) {
                // IdentityDisk v1 on Android arm64. Read only through machine_id.
                byte[] prefix = new byte[32];
                new java.io.DataInputStream(in).readFully(prefix);
                ByteBuffer bytes = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN);
                long xuid = bytes.getLong(16);
                if (java.util.Arrays.equals(IDENTITY_MAGIC, java.util.Arrays.copyOf(prefix, 8))
                        && bytes.getInt(8) == 1 && xuid != 0 && bytes.getLong(24) != 0) {
                    return String.format(Locale.ROOT, "%016X", xuid);
                }
            } catch (IOException e) {
                Log.w(TAG, "Could not read the local save profile", e);
            }
        }
        return SHARED_XUID;
    }

    static List<SaveSlotInfo> listSaves(File dataRoot) {
        List<SaveSlotInfo> out = new ArrayList<>();
        for (String xuid : listXuids(dataRoot)) {
            out.addAll(listSaves(titleRoot(dataRoot, xuid), xuid));
        }
        out.sort((a, b) -> {
            int cmp = Long.compare(b.modifiedMs, a.modifiedMs);
            return cmp != 0 ? cmp : a.slotName.compareToIgnoreCase(b.slotName);
        });
        return out;
    }

    private static List<SaveSlotInfo> listSaves(File title, String xuid) {
        List<SaveSlotInfo> out = new ArrayList<>();
        File contentRoot = new File(title, SAVES_TYPE_DIR);
        File headersRoot = new File(new File(title, HEADERS_DIR), SAVES_TYPE_DIR);
        File[] slotDirs = contentRoot.listFiles();
        if (slotDirs == null) return out;
        for (File slotDir : slotDirs) {
            String slotName = slotDir.getName();
            if (!slotDir.isDirectory() || !SLOT_NAME_PATTERN.matcher(slotName).matches()) continue;
            File thumb = new File(slotDir, THUMBNAIL_NAME);
            File headerFile = new File(headersRoot, slotName + ".header");
            String displayName = slotName;
            ParsedHeader parsed = null;
            if (headerFile.isFile()) {
                try {
                    parsed = parseHeader(readAllBytesLimited(headerFile, MAX_ENTRY_BYTES));
                    if (parsed != null && !parsed.displayName.isEmpty()) displayName = parsed.displayName;
                } catch (IOException e) {
                    Log.w(TAG, "Failed to read header " + headerFile, e);
                }
            }
            File payload = findPayloadFile(slotDir, slotName, parsed);
            if (payload == null || payload.length() == 0) continue;
            String episode = inferEpisodeTag(slotName, displayName);
            out.add(new SaveSlotInfo(xuid, slotName, displayName, episode,
                    payload.length(), payload.lastModified(), parsed != null, thumb.isFile(),
                    slotDir, payload, thumb, headerFile));
        }
        return out;
    }

    static List<String> buildTargetSlotChoices(File dataRoot, String targetXuid,
                                               String originalSlot, boolean zh) {
        List<String> candidates = new ArrayList<>();
        if (originalSlot != null && !originalSlot.isEmpty() && !originalSlot.startsWith("SGTA4")) {
            candidates.add(originalSlot);
        }
        for (int i = 0; i <= 11; ++i) {
            candidates.add(String.format(Locale.ROOT, "SGTA4%02d", i));
        }
        candidates.add("SGTA412");
        if (originalSlot != null && !candidates.contains(originalSlot)) {
            candidates.add(0, originalSlot);
        }

        Map<String, SaveSlotInfo> existing = new LinkedHashMap<>();
        for (SaveSlotInfo info : listSaves(dataRoot)) {
            if (info.xuid.equals(targetXuid)) {
                existing.put(info.slotName, info);
            }
        }

        List<String> labels = new ArrayList<>(candidates.size());
        for (String slot : candidates) {
            SaveSlotInfo cur = existing.get(slot);
            String slotNote;
            if ("SGTA412".equals(slot)) {
                slotNote = zh ? "自动存档槽" : "Autosave";
            } else if (slot.startsWith("SGTA4") && slot.length() == 7) {
                try {
                    int n = Integer.parseInt(slot.substring(5)) + 1;
                    slotNote = zh ? ("槽位 " + n) : ("Slot " + n);
                } catch (NumberFormatException ignored) {
                    slotNote = slot;
                }
            } else {
                slotNote = slot;
            }
            String status = cur == null
                    ? (zh ? "空槽位" : "Empty")
                    : ((zh ? "已有: " : "Occupied: ") + cur.displayName);
            labels.add(slot + " (" + slotNote + ") · " + status);
        }
        return labels;
    }

    static String extractSlotFromChoiceLabel(String label) {
        int sp = label.indexOf(' ');
        return sp > 0 ? label.substring(0, sp).trim() : label.trim();
    }

    private static File findPayloadFile(File slotDir, String slotName, ParsedHeader header) {
        File exact = new File(slotDir, slotName);
        if (exact.isFile()) return exact;
        if (header != null && isSafeSingleSegment(header.fileName)
                && !THUMBNAIL_NAME.equals(header.fileName)) {
            File named = new File(slotDir, header.fileName);
            if (named.isFile()) return named;
        }
        return null;
    }

    static String inferEpisodeTag(String slotName, String displayName) {
        String lowerName = displayName != null ? displayName.toLowerCase(Locale.ROOT) : "";
        String lowerSlot = slotName != null ? slotName.toLowerCase(Locale.ROOT) : "";
        if (lowerName.contains("tlad") || lowerName.contains("lost and damned")
                || lowerName.contains("失落与诅咒") || lowerSlot.contains("tlad")) {
            return "TLAD";
        }
        if (lowerName.contains("tbogt") || lowerName.contains("gay tony")
                || lowerName.contains("ballad") || lowerName.contains("夜生活")
                || lowerSlot.contains("tbogt")) {
            return "TBoGT";
        }
        return "GTA IV / EFLC";
    }

    /** Parses an {@code XCONTENT_AGGREGATE_DATA} header buffer, or returns null if invalid. */
    static ParsedHeader parseHeader(byte[] bytes) {
        if (bytes == null || bytes.length < HEADER_SIZE) return null;
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        int deviceId = buf.getInt(OFF_DEVICE_ID);
        int contentType = buf.getInt(OFF_CONTENT_TYPE);
        if (contentType != CONTENT_TYPE_SAVED_GAME) return null;
        int titleId = buf.getInt(OFF_TITLE_ID);
        if (titleId != TITLE_ID_GTA4 && titleId != -1) return null;

        int nameByteLen = 0;
        while (nameByteLen + 1 < LEN_DISPLAY_NAME_BYTES) {
            if (bytes[OFF_DISPLAY_NAME + nameByteLen] == 0
                    && bytes[OFF_DISPLAY_NAME + nameByteLen + 1] == 0) {
                break;
            }
            nameByteLen += 2;
        }
        String displayName = new String(bytes, OFF_DISPLAY_NAME, nameByteLen, StandardCharsets.UTF_16BE).trim();

        int fileLen = 0;
        while (fileLen < LEN_FILE_NAME_BYTES && bytes[OFF_FILE_NAME + fileLen] != 0) {
            fileLen++;
        }
        String fileName = new String(bytes, OFF_FILE_NAME, fileLen, StandardCharsets.US_ASCII).trim();
        long xuid = buf.getLong(OFF_XUID);
        return new ParsedHeader(deviceId, contentType, displayName, fileName, xuid, titleId);
    }

    /** Returns a copy of {@code headerBytes} patched for export (zero XUID) or import (target XUID & slot). */
    static byte[] patchHeader(byte[] headerBytes, String slotName, long xuidValue) {
        byte[] copy = new byte[Math.max(HEADER_SIZE, headerBytes.length)];
        System.arraycopy(headerBytes, 0, copy, 0, headerBytes.length);
        ByteBuffer buf = ByteBuffer.wrap(copy).order(ByteOrder.BIG_ENDIAN);
        if (buf.getInt(OFF_DEVICE_ID) == 0) {
            buf.putInt(OFF_DEVICE_ID, 1);
        }
        buf.putInt(OFF_CONTENT_TYPE, CONTENT_TYPE_SAVED_GAME);
        if (slotName != null && !slotName.isEmpty()) {
            byte[] ascii = slotName.getBytes(StandardCharsets.US_ASCII);
            int n = Math.min(ascii.length, LEN_FILE_NAME_BYTES);
            for (int i = 0; i < LEN_FILE_NAME_BYTES; ++i) {
                copy[OFF_FILE_NAME + i] = i < n ? ascii[i] : 0;
            }
            copy[OFF_PADDING] = 0;
            copy[OFF_PADDING + 1] = 0;
        }
        buf.putLong(OFF_XUID, xuidValue);
        buf.putInt(OFF_TITLE_ID, TITLE_ID_GTA4);
        return copy;
    }

    static void exportToZip(List<SaveSlotInfo> slots, OutputStream out, String appVersion)
            throws IOException {
        if (slots == null || slots.isEmpty()) {
            throw new IOException("no saves selected to export");
        }
        Set<String> names = new HashSet<>();
        List<ArchiveSlot> archiveSlots = new ArrayList<>();
        long totalBytes = 0;
        int entryCount = 1;
        for (SaveSlotInfo slot : slots) {
            if (!names.add(slot.slotName.toUpperCase(Locale.ROOT))) {
                throw new IOException("duplicate save slot: " + slot.slotName);
            }
            ArchiveSlot archiveSlot = readLocalSlot(slot);
            archiveSlots.add(archiveSlot);
            totalBytes += archiveSlot.payloadBytes.length + archiveSlot.headerBytes.length;
            entryCount += 2;
            if (archiveSlot.thumbnailBytes != null) {
                totalBytes += archiveSlot.thumbnailBytes.length;
                entryCount++;
            }
            for (byte[] extra : archiveSlot.extraFiles.values()) totalBytes += extra.length;
            entryCount += archiveSlot.extraFiles.size();
            if (totalBytes > MAX_ZIP_BYTES || entryCount > MAX_ZIP_ENTRIES) {
                throw new IOException("save archive exceeds size limit");
            }
        }
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            JSONObject manifest = new JSONObject();
            JSONArray slotArray = new JSONArray();
            try {
                manifest.put("format", "libertyrecomp-save-zip-v1");
                manifest.put("title_id", TITLE_DIR);
                manifest.put("exported_at_ms", System.currentTimeMillis());
                manifest.put("app_version", appVersion != null ? appVersion : "");
            } catch (JSONException ignored) {
            }

            for (int i = 0; i < slots.size(); i++) {
                SaveSlotInfo slot = slots.get(i);
                ArchiveSlot archiveSlot = archiveSlots.get(i);
                String prefix = SAVES_TYPE_DIR + "/" + slot.slotName + "/";
                writeZipBytesEntry(zip, prefix + slot.slotName, archiveSlot.payloadBytes);
                if (archiveSlot.thumbnailBytes != null) {
                    writeZipBytesEntry(zip, prefix + THUMBNAIL_NAME, archiveSlot.thumbnailBytes);
                }
                for (Map.Entry<String, byte[]> extra : archiveSlot.extraFiles.entrySet()) {
                    writeZipBytesEntry(zip, prefix + extra.getKey(), extra.getValue());
                }

                writeZipBytesEntry(zip, HEADERS_DIR + "/" + SAVES_TYPE_DIR + "/"
                        + slot.slotName + ".header", patchHeader(archiveSlot.headerBytes, slot.slotName, 0L));

                try {
                    JSONObject item = new JSONObject();
                    item.put("slot", slot.slotName);
                    item.put("display_name", slot.displayName);
                    item.put("episode", slot.episodeTag);
                    item.put("bytes", slot.payloadBytes);
                    item.put("modified_ms", slot.modifiedMs);
                    slotArray.put(item);
                } catch (JSONException ignored) {
                }
            }
            try {
                manifest.put("slots", slotArray);
            } catch (JSONException ignored) {
            }
            byte[] manifestBytes = manifest.toString().getBytes(StandardCharsets.UTF_8);
            if (totalBytes + manifestBytes.length > MAX_ZIP_BYTES) throw new IOException("save archive exceeds size limit");
            writeZipBytesEntry(zip, MANIFEST_NAME, manifestBytes);
        }
    }

    private static ArchiveSlot readLocalSlot(SaveSlotInfo slot) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        File[] children = slot.slotDir.listFiles();
        if (children == null) throw new IOException("cannot read save slot " + slot.slotName);
        long totalBytes = 0;
        for (File file : children) {
            if (!isSafeSingleSegment(file.getName())
                    || !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) continue;
            byte[] data = readAllBytesLimited(file, MAX_ENTRY_BYTES);
            totalBytes += data.length;
            if (totalBytes > MAX_ZIP_BYTES || files.size() >= MAX_ZIP_ENTRIES) {
                throw new IOException("save slot exceeds size limit: " + slot.slotName);
            }
            files.put(file.getName(), data);
        }
        byte[] header = slot.headerFile.isFile() ? readAllBytesLimited(slot.headerFile, MAX_ENTRY_BYTES) : null;
        return validateSlot(slot.slotName, files, header);
    }

    /**
     * Reads and validates a save ZIP archive without writing anything to disk yet.
     */
    static ImportPlan inspectImportZip(InputStream rawIn) throws IOException {
        Map<String, byte[]> headers = new LinkedHashMap<>();
        Map<String, Map<String, byte[]>> slotFiles = new LinkedHashMap<>();
        long totalBytes = 0;
        int entryCount = 0;

        try (ZipInputStream zip = new ZipInputStream(rawIn)) {
            ZipEntry entry;
            byte[] buf = new byte[16 * 1024];
            while ((entry = zip.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw new IOException("archive contains too many entries");
                }
                String name = entry.getName().replace('\\', '/');
                if (name.startsWith("/") || name.matches("(?:^|.*/)\\.{1,2}(?:/.*|$)")) {
                    throw new IOException("invalid ZIP path: " + name);
                }

                String relative = archiveRelativePath(name);
                Matcher headerMatch = HEADER_PATH_PATTERN.matcher(relative);
                Matcher slotMatch = SLOT_PATH_PATTERN.matcher(relative);
                Matcher shortMatch = SHORT_SLOT_PATTERN.matcher(relative);
                boolean isHeader = !entry.isDirectory() && headerMatch.matches();
                boolean isSlot = !entry.isDirectory() && (slotMatch.matches() || shortMatch.matches());
                ByteArrayOutputStream baos = isHeader || isSlot ? new ByteArrayOutputStream() : null;
                long entryBytes = 0;
                int read;
                while ((read = zip.read(buf)) > 0) {
                    totalBytes += read;
                    entryBytes += read;
                    if (entryBytes > MAX_ENTRY_BYTES || totalBytes > MAX_ZIP_BYTES) {
                        throw new IOException("save archive exceeds size limit");
                    }
                    if (baos != null) baos.write(buf, 0, read);
                }
                if (isHeader) {
                    if (headers.putIfAbsent(headerMatch.group(1), baos.toByteArray()) != null) {
                        throw new IOException("duplicate save header: " + name);
                    }
                } else if (isSlot) {
                    Matcher match = slotMatch.matches() ? slotMatch : shortMatch;
                    String file = match.group(2);
                    if (!isSafeSingleSegment(file)) continue;
                    Map<String, byte[]> files = slotFiles.computeIfAbsent(match.group(1), k -> new LinkedHashMap<>());
                    if (files.putIfAbsent(file, baos.toByteArray()) != null) {
                        throw new IOException("duplicate save file: " + name);
                    }
                }
            }
        }

        if (slotFiles.isEmpty()) {
            throw new IOException("no GTA IV Xbox 360 save folders found in archive");
        }

        List<ArchiveSlot> validated = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (Map.Entry<String, Map<String, byte[]>> e : slotFiles.entrySet()) {
            String slotName = e.getKey();
            if (!headers.containsKey(slotName) && !SAVE_SLOT_PATTERN.matcher(slotName).matches()
                    && !e.getValue().containsKey(slotName)) continue;
            if (!names.add(slotName.toUpperCase(Locale.ROOT))) throw new IOException("duplicate slot " + slotName);
            validated.add(validateSlot(slotName, e.getValue(), headers.get(slotName)));
        }
        if (validated.isEmpty()) throw new IOException("no GTA IV Xbox 360 save folders found in archive");

        Collections.sort(validated, (a, b) -> a.slotName.compareToIgnoreCase(b.slotName));
        return new ImportPlan(validated, "LibertyRecomp Save ZIP");
    }

    private static String archiveRelativePath(String path) {
        String wrapped = "/" + path;
        int saves = wrapped.toLowerCase(Locale.ROOT).lastIndexOf("/saves/");
        return saves >= 0 ? wrapped.substring(saves + "/saves/".length()) : path;
    }

    private static ArchiveSlot validateSlot(String slotName, Map<String, byte[]> files, byte[] headerBytes)
            throws IOException {
        if (!SLOT_NAME_PATTERN.matcher(slotName).matches()) throw new IOException("invalid save slot: " + slotName);
        ParsedHeader parsed = parseHeader(headerBytes);
        if (headerBytes != null && parsed == null) throw new IOException("invalid header for slot " + slotName);

        String payloadName = slotName;
        if (!files.containsKey(payloadName) && parsed != null && !THUMBNAIL_NAME.equals(parsed.fileName)) {
            payloadName = parsed.fileName;
        }
        byte[] payload = files.get(payloadName);
        if (payload == null || payload.length == 0) throw new IOException("missing save data for slot " + slotName);
        if (parsed == null) {
            if (!SAVE_SLOT_PATTERN.matcher(slotName).matches() || !looksLikeXboxSave(payload)) {
                throw new IOException("missing header for slot " + slotName);
            }
            headerBytes = patchHeader(new byte[HEADER_SIZE], slotName, 0L);
            byte[] displayName = slotName.getBytes(StandardCharsets.UTF_16BE);
            System.arraycopy(displayName, 0, headerBytes, OFF_DISPLAY_NAME, displayName.length);
            parsed = parseHeader(headerBytes);
        }

        Map<String, byte[]> extras = new LinkedHashMap<>(files);
        extras.remove(payloadName);
        byte[] thumbnail = extras.remove(THUMBNAIL_NAME);
        if (thumbnail != null && !looksLikeImage(thumbnail)) thumbnail = null;
        return new ArchiveSlot(slotName, payload, headerBytes, thumbnail, extras, parsed,
                inferEpisodeTag(slotName, parsed.displayName));
    }

    private static boolean looksLikeXboxSave(byte[] payload) {
        if (payload.length < 0x38) return false;
        ByteBuffer data = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN);
        return data.getInt(0) == 0x38 && data.getInt(4) == payload.length
                && data.getLong(12) == 0x53415645424c4f43L && payload[20] == 'K';
    }

    /**
     * Imports validated save slots into {@code targetXuid}, adapting XUID and
     * slot filenames in headers, and backing up any overwritten existing slots first.
     */
    static synchronized ImportOutcome executeImport(File dataRoot, String targetXuid, List<ArchiveSlot> slots,
                                       String singleTargetSlotOverride, String appVersion)
            throws IOException {
        if (slots == null || slots.isEmpty()) {
            throw new IOException("nothing to import");
        }
        if (targetXuid == null || !XUID_PATTERN.matcher(targetXuid).matches()) {
            throw new IOException("invalid save profile");
        }
        String effectiveXuid = targetXuid.toUpperCase(Locale.ROOT);
        long xuidVal = Long.parseUnsignedLong(effectiveXuid, 16);
        File title = titleRoot(dataRoot, effectiveXuid);
        File contentRoot = new File(title, SAVES_TYPE_DIR);
        File headersRoot = new File(new File(title, HEADERS_DIR), SAVES_TYPE_DIR);

        // Identify existing slots that would be overwritten, and back them up first.
        List<SaveSlotInfo> toBackup = new ArrayList<>();
        Map<String, SaveSlotInfo> existingBySlot = new LinkedHashMap<>();
        for (SaveSlotInfo cur : listSaves(title, effectiveXuid)) {
            existingBySlot.put(cur.slotName, cur);
        }
        Map<String, ArchiveSlot> destinations = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        for (ArchiveSlot slot : slots) {
            String dstSlot = (slots.size() == 1 && singleTargetSlotOverride != null
                    && !singleTargetSlotOverride.isEmpty())
                    ? singleTargetSlotOverride : slot.slotName;
            if (!SLOT_NAME_PATTERN.matcher(dstSlot).matches()) {
                throw new IOException("invalid target slot: " + dstSlot);
            }
            if (!names.add(dstSlot.toUpperCase(Locale.ROOT))
                    || slot.extraFiles.keySet().stream().anyMatch(dstSlot::equalsIgnoreCase)) {
                throw new IOException("save file collision for target slot " + dstSlot);
            }
            SaveSlotInfo existing = existingBySlot.get(dstSlot);
            if (existing != null) {
                toBackup.add(existing);
            } else if (Files.exists(new File(contentRoot, dstSlot).toPath(), LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(new File(headersRoot, dstSlot + ".header").toPath(), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("cannot back up existing slot " + dstSlot);
            }
            destinations.put(dstSlot, slot);
        }

        File backupFile = null;
        if (!toBackup.isEmpty()) {
            File backupsDir = backupRoot(dataRoot);
            if (!backupsDir.isDirectory() && !backupsDir.mkdirs()) {
                throw new IOException("cannot create backup directory " + backupsDir);
            }
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            String suffix = toBackup.size() == 1 ? toBackup.get(0).slotName : (toBackup.size() + "slots");
            backupFile = Files.createTempFile(backupsDir.toPath(), "auto-backup-" + stamp + "-" + suffix + "-", ".zip").toFile();
            try (OutputStream bos = new FileOutputStream(backupFile)) {
                exportToZip(toBackup, bos, appVersion);
            } catch (IOException e) {
                Files.deleteIfExists(backupFile.toPath());
                throw e;
            }
        }

        Files.createDirectories(contentRoot.toPath());
        Files.createDirectories(headersRoot.toPath());
        File staging = Files.createTempDirectory(title.toPath(), ".import-").toFile();
        Map<File, File> moves = new LinkedHashMap<>();
        boolean keepStaging = false;
        try {
            for (Map.Entry<String, ArchiveSlot> entry : destinations.entrySet()) {
                String dstSlot = entry.getKey();
                ArchiveSlot src = entry.getValue();
                File work = new File(staging, dstSlot);
                File slotDir = Files.createDirectories(new File(work, "new").toPath()).toFile();
                writeBytes(new File(slotDir, dstSlot), src.payloadBytes);
                if (src.thumbnailBytes != null && src.thumbnailBytes.length > 0) {
                    writeBytes(new File(slotDir, THUMBNAIL_NAME), src.thumbnailBytes);
                }
                for (Map.Entry<String, byte[]> extra : src.extraFiles.entrySet()) {
                    writeBytes(new File(slotDir, extra.getKey()), extra.getValue());
                }
                writeBytes(new File(work, "new.header"), patchHeader(src.headerBytes, dstSlot, xuidVal));
            }

            for (String dstSlot : destinations.keySet()) {
                File work = new File(staging, dstSlot);
                File finalSlot = new File(contentRoot, dstSlot);
                File finalHeader = new File(headersRoot, dstSlot + ".header");
                if (existingBySlot.containsKey(dstSlot)) {
                    moveForImport(finalSlot, new File(work, "old"), moves);
                    if (finalHeader.exists()) {
                        moveForImport(finalHeader, new File(work, "old.header"), moves);
                    }
                }
                moveForImport(new File(work, "new"), finalSlot, moves);
                moveForImport(new File(work, "new.header"), finalHeader, moves);
            }
        } catch (IOException | RuntimeException e) {
            List<Map.Entry<File, File>> applied = new ArrayList<>(moves.entrySet());
            Collections.reverse(applied);
            for (Map.Entry<File, File> move : applied) {
                try {
                    Files.move(move.getValue().toPath(), move.getKey().toPath());
                } catch (IOException rollbackError) {
                    e.addSuppressed(rollbackError);
                    keepStaging = true;
                }
            }
            if (keepStaging) throw new IOException("restore interrupted; original files kept in " + staging, e);
            throw e;
        } finally {
            if (!keepStaging) deleteRecursively(staging);
        }
        return new ImportOutcome(destinations.size(), toBackup.size(), effectiveXuid, backupFile);
    }

    private static void moveForImport(File from, File to, Map<File, File> moves) throws IOException {
        Files.move(from.toPath(), to.toPath());
        moves.put(from, to);
    }

    private static boolean isSafeSingleSegment(String name) {
        return name != null && !name.isEmpty() && !name.startsWith(".")
                && !name.contains("/") && !name.contains("\\") && !name.contains(":") && name.indexOf(0) < 0;
    }

    private static boolean looksLikeImage(byte[] data) {
        if (data.length >= 8 && data[0] == (byte) 0x89 && data[1] == 'P'
                && data[2] == 'N' && data[3] == 'G') {
            return true;
        }
        return BitmapFactory.decodeByteArray(data, 0, data.length) != null;
    }

    private static byte[] readAllBytesLimited(File file, long maxBytes) throws IOException {
        if (file.length() > maxBytes) {
            throw new IOException("file too large: " + file.getName());
        }
        byte[] buf = new byte[(int) file.length()];
        try (InputStream in = new FileInputStream(file)) {
            int offset = 0;
            while (offset < buf.length) {
                int r = in.read(buf, offset, buf.length - offset);
                if (r <= 0) break;
                offset += r;
            }
            if (offset != buf.length) {
                throw new IOException("short read on " + file.getName());
            }
        }
        return buf;
    }

    private static void writeBytes(File outFile, byte[] data) throws IOException {
        try (OutputStream out = new FileOutputStream(outFile, false)) {
            out.write(data);
        }
    }

    private static void writeZipBytesEntry(ZipOutputStream zip, String name, byte[] bytes)
            throws IOException {
        ZipEntry entry = new ZipEntry(name);
        zip.putNextEntry(entry);
        zip.write(bytes);
        zip.closeEntry();
    }

    private static void deleteRecursively(File file) {
        File[] children = Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS) ? file.listFiles() : null;
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}

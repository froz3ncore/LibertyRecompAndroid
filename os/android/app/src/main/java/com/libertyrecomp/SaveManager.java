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
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
    static final String DEFAULT_XUID = "B13EBABEBABEBABE";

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
    private static final Pattern SLOT_PATH_PATTERN = Pattern.compile(
            "^(?:[0-9A-Fa-f]{16}/)?(?:545407[Ff]2/)?(?:LibertySave/)?00000001/([^/]+)/(.+)$");
    private static final Pattern HEADER_PATH_PATTERN = Pattern.compile(
            "^(?:[0-9A-Fa-f]{16}/)?(?:545407[Ff]2/)?(?:LibertySave/)?Headers/00000001/([^/]+)\\.header$");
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
        return new File(dataRoot, "LibertyRecomp/saves");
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
                    out.add(child.getName().toUpperCase(Locale.ROOT));
                }
            }
        }
        Collections.sort(out);
        return out;
    }

    /** Picks the active profile XUID on this device, falling back to ReXGlue's default offline XUID. */
    static String resolveTargetXuid(File dataRoot) {
        File root = savesRoot(dataRoot);
        File[] children = root.listFiles();
        String bestWithSaves = null;
        long bestSavesMtime = -1L;
        String bestTitleDir = null;
        long bestTitleMtime = -1L;
        String bestAnyXuid = null;
        long bestAnyMtime = -1L;

        if (children != null) {
            for (File child : children) {
                if (!child.isDirectory() || !XUID_PATTERN.matcher(child.getName()).matches()) {
                    continue;
                }
                String name = child.getName().toUpperCase(Locale.ROOT);
                long mtime = child.lastModified();
                if (mtime > bestAnyMtime) {
                    bestAnyMtime = mtime;
                    bestAnyXuid = name;
                }
                File titleDir = new File(child, TITLE_DIR);
                if (titleDir.isDirectory()) {
                    if (titleDir.lastModified() > bestTitleMtime) {
                        bestTitleMtime = titleDir.lastModified();
                        bestTitleDir = name;
                    }
                    File contentDir = new File(titleDir, SAVES_TYPE_DIR);
                    File[] slots = contentDir.listFiles();
                    if (slots != null && slots.length > 0 && contentDir.lastModified() > bestSavesMtime) {
                        bestSavesMtime = contentDir.lastModified();
                        bestWithSaves = name;
                    }
                }
            }
        }
        if (bestWithSaves != null) return bestWithSaves;
        if (bestTitleDir != null) return bestTitleDir;
        if (bestAnyXuid != null) return bestAnyXuid;
        return DEFAULT_XUID;
    }

    static List<SaveSlotInfo> listSaves(File dataRoot) {
        List<SaveSlotInfo> out = new ArrayList<>();
        for (String xuid : listXuids(dataRoot)) {
            File title = titleRoot(dataRoot, xuid);
            File contentRoot = new File(title, SAVES_TYPE_DIR);
            File headersRoot = new File(new File(title, HEADERS_DIR), SAVES_TYPE_DIR);
            File[] slotDirs = contentRoot.listFiles();
            if (slotDirs == null) continue;
            for (File slotDir : slotDirs) {
                if (!slotDir.isDirectory() || slotDir.getName().startsWith(".")) continue;
                String slotName = slotDir.getName();
                File payload = findPayloadFile(slotDir, slotName);
                if (payload == null || !payload.isFile()) continue;
                File thumb = new File(slotDir, THUMBNAIL_NAME);
                File headerFile = new File(headersRoot, slotName + ".header");
                String displayName = slotName;
                boolean hasHeader = false;
                if (headerFile.isFile()) {
                    try {
                        byte[] raw = readAllBytesLimited(headerFile, MAX_ENTRY_BYTES);
                        ParsedHeader parsed = parseHeader(raw);
                        if (parsed != null) {
                            hasHeader = true;
                            if (!parsed.displayName.isEmpty()) {
                                displayName = parsed.displayName;
                            }
                        }
                    } catch (IOException e) {
                        Log.w(TAG, "Failed to read header " + headerFile, e);
                    }
                }
                String episode = inferEpisodeTag(slotName, displayName);
                out.add(new SaveSlotInfo(
                        xuid, slotName, displayName, episode,
                        payload.length(), payload.lastModified(),
                        hasHeader, thumb.isFile(),
                        slotDir, payload, thumb, headerFile));
            }
        }
        Collections.sort(out, (a, b) -> {
            int cmp = Long.compare(b.modifiedMs, a.modifiedMs);
            return cmp != 0 ? cmp : a.slotName.compareToIgnoreCase(b.slotName);
        });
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
            if (info.xuid.equalsIgnoreCase(targetXuid)) {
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

    static File findPayloadFile(File slotDir, String slotName) {
        File exact = new File(slotDir, slotName);
        if (exact.isFile()) return exact;
        File[] files = slotDir.listFiles();
        if (files == null) return null;
        File candidate = null;
        for (File f : files) {
            if (!f.isFile() || THUMBNAIL_NAME.equals(f.getName()) || f.getName().startsWith(".")) {
                continue;
            }
            if (candidate == null || f.length() > candidate.length()) {
                candidate = f;
            }
        }
        return candidate;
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

    static long parseXuidHex(String xuid) {
        if (xuid == null || !XUID_PATTERN.matcher(xuid).matches()) {
            return Long.parseUnsignedLong(DEFAULT_XUID, 16);
        }
        return Long.parseUnsignedLong(xuid, 16);
    }

    static void exportToZip(List<SaveSlotInfo> slots, OutputStream out, String appVersion)
            throws IOException {
        if (slots == null || slots.isEmpty()) {
            throw new IOException("no saves selected to export");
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

            for (SaveSlotInfo slot : slots) {
                if (!slot.hasHeader || slot.headerFile == null || !slot.headerFile.isFile()) {
                    throw new IOException("missing header file for " + slot.slotName);
                }
                if (slot.payloadFile == null || !slot.payloadFile.isFile()) {
                    throw new IOException("missing save payload for " + slot.slotName);
                }

                // Write all files from slot directory except symlinks/hidden files.
                File[] slotFiles = slot.slotDir.listFiles();
                if (slotFiles != null) {
                    for (File file : slotFiles) {
                        if (!file.isFile() || file.getName().startsWith(".")) continue;
                        String entryName = SAVES_TYPE_DIR + "/" + slot.slotName + "/" + file.getName();
                        writeZipFileEntry(zip, entryName, file);
                    }
                }

                // Write header with account XUID stripped so backups carry no identity.
                byte[] rawHeader = readAllBytesLimited(slot.headerFile, MAX_ENTRY_BYTES);
                byte[] cleanHeader = patchHeader(rawHeader, slot.slotName, 0L);
                writeZipBytesEntry(zip, HEADERS_DIR + "/" + SAVES_TYPE_DIR + "/"
                        + slot.slotName + ".header", cleanHeader);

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
            writeZipBytesEntry(zip, MANIFEST_NAME,
                    manifest.toString().getBytes(StandardCharsets.UTF_8));
        }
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
                if (entry.isDirectory()) continue;
                entryCount++;
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw new IOException("archive contains too many entries");
                }
                String name = entry.getName().replace('\\', '/');
                while (name.startsWith("/")) name = name.substring(1);
                if (name.isEmpty() || name.contains("..") || name.startsWith("__MACOSX/")) {
                    continue;
                }
                String baseName = name.substring(name.lastIndexOf('/') + 1);
                if (baseName.startsWith(".") || MANIFEST_NAME.equals(name)) {
                    continue;
                }

                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                int read;
                while ((read = zip.read(buf)) > 0) {
                    totalBytes += read;
                    if (baos.size() + read > MAX_ENTRY_BYTES || totalBytes > MAX_ZIP_BYTES) {
                        throw new IOException("save archive exceeds size limit");
                    }
                    baos.write(buf, 0, read);
                }
                byte[] data = baos.toByteArray();

                Matcher headerMatch = HEADER_PATH_PATTERN.matcher(name);
                if (headerMatch.matches()) {
                    headers.put(headerMatch.group(1), data);
                    continue;
                }
                Matcher slotMatch = SLOT_PATH_PATTERN.matcher(name);
                if (slotMatch.matches()) {
                    String slot = slotMatch.group(1);
                    String relFile = slotMatch.group(2);
                    if (!relFile.contains("/")) {
                        slotFiles.computeIfAbsent(slot, k -> new LinkedHashMap<>()).put(relFile, data);
                    }
                    continue;
                }
                Matcher shortMatch = SHORT_SLOT_PATTERN.matcher(name);
                if (shortMatch.matches()) {
                    String first = shortMatch.group(1);
                    String second = shortMatch.group(2);
                    if (!HEADERS_DIR.equalsIgnoreCase(first)) {
                        slotFiles.computeIfAbsent(first, k -> new LinkedHashMap<>()).put(second, data);
                    }
                }
            }
        }

        if (slotFiles.isEmpty()) {
            throw new IOException("no GTA IV Xbox 360 save folders found in archive");
        }

        List<ArchiveSlot> validated = new ArrayList<>();
        for (Map.Entry<String, Map<String, byte[]>> e : slotFiles.entrySet()) {
            String slotName = e.getKey();
            if (!isSafeSingleSegment(slotName)) {
                throw new IOException("invalid save slot name: " + slotName);
            }
            Map<String, byte[]> files = e.getValue();
            byte[] headerBytes = headers.get(slotName);
            if (headerBytes == null) {
                throw new IOException("missing header for slot " + slotName);
            }
            ParsedHeader parsed = parseHeader(headerBytes);
            if (parsed == null) {
                throw new IOException("invalid Xbox 360 save header for slot " + slotName);
            }

            // Prefer file named <slotName> or header's fileName; verify non-empty payload.
            byte[] payload = files.get(slotName);
            String matchedPayloadKey = slotName;
            if (payload == null && !parsed.fileName.isEmpty()) {
                payload = files.get(parsed.fileName);
                matchedPayloadKey = parsed.fileName;
            }
            if (payload == null || payload.length == 0) {
                throw new IOException("missing or empty save data file for slot " + slotName);
            }

            byte[] thumb = files.get(THUMBNAIL_NAME);
            if (thumb != null && thumb.length > 0 && !looksLikeImage(thumb)) {
                throw new IOException("corrupted thumbnail in slot " + slotName);
            }

            Map<String, byte[]> extras = new LinkedHashMap<>();
            for (Map.Entry<String, byte[]> f : files.entrySet()) {
                String fname = f.getKey();
                if (!fname.equals(matchedPayloadKey) && !THUMBNAIL_NAME.equals(fname)) {
                    extras.put(fname, f.getValue());
                }
            }

            validated.add(new ArchiveSlot(
                    slotName, payload, headerBytes, thumb, extras, parsed,
                    inferEpisodeTag(slotName, parsed.displayName)));
        }

        Collections.sort(validated, (a, b) -> a.slotName.compareToIgnoreCase(b.slotName));
        String sourceType = headers.size() > 0 ? "LibertyRecomp Save ZIP" : "Unknown";
        return new ImportPlan(validated, sourceType);
    }

    /**
     * Imports validated save slots into {@code targetXuid}, adapting XUID and
     * slot filenames in headers, and backing up any overwritten existing slots first.
     */
    static ImportOutcome executeImport(File dataRoot, String targetXuid, List<ArchiveSlot> slots,
                                       String singleTargetSlotOverride, String appVersion)
            throws IOException {
        if (slots == null || slots.isEmpty()) {
            throw new IOException("nothing to import");
        }
        String effectiveXuid = XUID_PATTERN.matcher(targetXuid).matches()
                ? targetXuid.toUpperCase(Locale.ROOT)
                : DEFAULT_XUID;
        long xuidVal = parseXuidHex(effectiveXuid);

        // Identify existing slots that would be overwritten, and back them up first.
        List<SaveSlotInfo> toBackup = new ArrayList<>();
        Map<String, SaveSlotInfo> existingBySlot = new LinkedHashMap<>();
        for (SaveSlotInfo cur : listSaves(dataRoot)) {
            if (cur.xuid.equalsIgnoreCase(effectiveXuid)) {
                existingBySlot.put(cur.slotName, cur);
            }
        }
        for (int i = 0; i < slots.size(); ++i) {
            String dstSlot = (slots.size() == 1 && singleTargetSlotOverride != null
                    && !singleTargetSlotOverride.isEmpty())
                    ? singleTargetSlotOverride
                    : slots.get(i).slotName;
            if (!isSafeSingleSegment(dstSlot)) {
                throw new IOException("invalid target slot: " + dstSlot);
            }
            SaveSlotInfo existing = existingBySlot.get(dstSlot);
            if (existing != null && !toBackup.contains(existing)) {
                toBackup.add(existing);
            }
        }

        File backupFile = null;
        if (!toBackup.isEmpty()) {
            File backupsDir = backupRoot(dataRoot);
            if (!backupsDir.isDirectory() && !backupsDir.mkdirs()) {
                throw new IOException("cannot create backup directory " + backupsDir);
            }
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            String suffix = toBackup.size() == 1 ? toBackup.get(0).slotName : (toBackup.size() + "slots");
            backupFile = new File(backupsDir, "auto-backup-" + stamp + "-" + suffix + ".zip");
            try (OutputStream bos = new FileOutputStream(backupFile)) {
                exportToZip(toBackup, bos, appVersion);
            }
        }

        File title = titleRoot(dataRoot, effectiveXuid);
        File contentRoot = new File(title, SAVES_TYPE_DIR);
        File headersRoot = new File(new File(title, HEADERS_DIR), SAVES_TYPE_DIR);
        if (!contentRoot.isDirectory() && !contentRoot.mkdirs()) {
            throw new IOException("cannot create " + contentRoot);
        }
        if (!headersRoot.isDirectory() && !headersRoot.mkdirs()) {
            throw new IOException("cannot create " + headersRoot);
        }

        int imported = 0;
        for (int i = 0; i < slots.size(); ++i) {
            ArchiveSlot src = slots.get(i);
            String dstSlot = (slots.size() == 1 && singleTargetSlotOverride != null
                    && !singleTargetSlotOverride.isEmpty())
                    ? singleTargetSlotOverride
                    : src.slotName;

            File staging = new File(contentRoot, ".import_" + dstSlot + "_" + System.nanoTime());
            deleteRecursively(staging);
            if (!staging.mkdirs()) {
                throw new IOException("cannot create staging dir " + staging);
            }
            try {
                writeBytes(new File(staging, dstSlot), src.payloadBytes);
                if (src.thumbnailBytes != null && src.thumbnailBytes.length > 0) {
                    writeBytes(new File(staging, THUMBNAIL_NAME), src.thumbnailBytes);
                }
                for (Map.Entry<String, byte[]> extra : src.extraFiles.entrySet()) {
                    if (isSafeSingleSegment(extra.getKey())) {
                        writeBytes(new File(staging, extra.getKey()), extra.getValue());
                    }
                }

                byte[] adaptedHeader = patchHeader(src.headerBytes, dstSlot, xuidVal);
                File tmpHeader = new File(headersRoot, "." + dstSlot + ".header.tmp");
                writeBytes(tmpHeader, adaptedHeader);

                File finalSlotDir = new File(contentRoot, dstSlot);
                deleteRecursively(finalSlotDir);
                if (!staging.renameTo(finalSlotDir)) {
                    copyDirectory(staging, finalSlotDir);
                    deleteRecursively(staging);
                }

                File finalHeader = new File(headersRoot, dstSlot + ".header");
                if (finalHeader.exists() && !finalHeader.delete()) {
                    throw new IOException("cannot replace " + finalHeader);
                }
                if (!tmpHeader.renameTo(finalHeader)) {
                    throw new IOException("cannot write " + finalHeader);
                }
                imported++;
            } catch (IOException e) {
                deleteRecursively(staging);
                throw e;
            }
        }
        return new ImportOutcome(imported, toBackup.size(), effectiveXuid, backupFile);
    }

    private static boolean isSafeSingleSegment(String name) {
        return name != null && !name.isEmpty() && !name.startsWith(".")
                && !name.contains("/") && !name.contains("\\") && !"..".equals(name);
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

    private static void writeZipFileEntry(ZipOutputStream zip, String name, File file)
            throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(file.lastModified());
        zip.putNextEntry(entry);
        byte[] buf = new byte[16 * 1024];
        try (InputStream in = new FileInputStream(file)) {
            int r;
            while ((r = in.read(buf)) > 0) {
                zip.write(buf, 0, r);
            }
        }
        zip.closeEntry();
    }

    private static void writeZipBytesEntry(ZipOutputStream zip, String name, byte[] bytes)
            throws IOException {
        ZipEntry entry = new ZipEntry(name);
        zip.putNextEntry(entry);
        zip.write(bytes);
        zip.closeEntry();
    }

    private static void copyDirectory(File src, File dst) throws IOException {
        if (!dst.isDirectory() && !dst.mkdirs()) {
            throw new IOException("cannot create " + dst);
        }
        File[] children = src.listFiles();
        if (children == null) return;
        for (File child : children) {
            File target = new File(dst, child.getName());
            if (child.isDirectory()) {
                copyDirectory(child, target);
            } else {
                writeBytes(target, readAllBytesLimited(child, MAX_ENTRY_BYTES));
            }
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}

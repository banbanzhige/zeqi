package com.zeqi.application.backup;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zeqi.application.backup.BackupModels.BackupManifest;
import com.zeqi.application.backup.BackupModels.ManifestFileEntry;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * 纯 JDK 21 原生 {@code java.util.zip} 跨端备份打包与安全解压校验器。
 * <ul>
 *     <li>ZIP 条目一律使用正斜杠 {@code /} 相对路径，确保 Windows / macOS / Linux 跨端互通；</li>
 *     <li>严格防 Zip Slip、符号链接、重复条目、白名单外文件（如 browser-data / auth-lock.json）及解压炸弹；</li>
 *     <li>全量校验 {@code manifest.json} 中声明的每个文件的字节大小与 SHA-256。</li>
 * </ul>
 */
final class BackupZipSupport {

    static final int MAX_ZIP_ENTRIES = 10_000;
    static final long MAX_SINGLE_ENTRY_BYTES = 256L * 1024 * 1024;
    static final long MAX_TOTAL_UNCOMPRESSED_BYTES = 1024L * 1024 * 1024;

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    record StagedSourceFile(String zipPath, Path sourceFile) {}

    record ExtractedBundle(BackupManifest manifest, Map<String, Path> extractedFiles, long totalBytes) {}

    private BackupZipSupport() {
    }

    static List<StagedSourceFile> collectDirectoryFiles(Path dir, String zipPrefix) throws IOException {
        List<StagedSourceFile> files = new ArrayList<>();
        if (dir == null || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return files;
        }
        String normalizedPrefix = zipPrefix.endsWith("/") ? zipPrefix : (zipPrefix + "/");
        Path root = dir.toAbsolutePath().normalize();
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> sorted = walk
                    .filter(p -> !p.equals(root))
                    .sorted(Comparator.comparing(p -> root.relativize(p).toString().replace('\\', '/')))
                    .toList();
            for (Path p : sorted) {
                if (Files.isSymbolicLink(p) || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String rel = root.relativize(p).toString().replace('\\', '/');
                // 跳过临时文件或系统元数据
                if (rel.startsWith(".") || rel.contains("/.") || rel.endsWith(".tmp")) {
                    continue;
                }
                String zipPath = normalizedPrefix + rel;
                validateAllowedEntryPath(zipPath);
                files.add(new StagedSourceFile(zipPath, p));
            }
        }
        return files;
    }

    static BackupManifest writeBundleZip(
            Path outputZip,
            BackupManifest manifestTemplate,
            List<StagedSourceFile> filesToPack
    ) throws IOException {
        List<ManifestFileEntry> manifestEntries = new ArrayList<>();
        for (StagedSourceFile item : filesToPack) {
            validateAllowedEntryPath(item.zipPath());
            if (!Files.isRegularFile(item.sourceFile(), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("待打包文件不存在或非法: " + item.zipPath());
            }
            long size = Files.size(item.sourceFile());
            String sha256 = sha256Hex(item.sourceFile());
            manifestEntries.add(ManifestFileEntry.builder()
                    .path(item.zipPath())
                    .size(size)
                    .sha256(sha256)
                    .build());
        }
        manifestTemplate.setFiles(manifestEntries);
        byte[] manifestBytes = MAPPER.writeValueAsBytes(manifestTemplate);

        Files.createDirectories(outputZip.getParent());
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(outputZip))) {
            // 1. 根目录 manifest.json
            ZipEntry manifestEntry = new ZipEntry(BackupModels.MANIFEST_ENTRY);
            zos.putNextEntry(manifestEntry);
            zos.write(manifestBytes);
            zos.closeEntry();

            // 2. 所有受控数据文件（正斜杠相对路径）
            byte[] buf = new byte[64 * 1024];
            for (StagedSourceFile item : filesToPack) {
                ZipEntry entry = new ZipEntry(item.zipPath());
                zos.putNextEntry(entry);
                try (InputStream in = Files.newInputStream(item.sourceFile())) {
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (n > 0) {
                            zos.write(buf, 0, n);
                        }
                    }
                }
                zos.closeEntry();
            }
        }
        return manifestTemplate;
    }

    /**
     * 安全解压并全量校验备份 ZIP（防 Zip Slip、防白名单外路径、防解压炸弹、强制校验每个文件大小与 SHA-256）。
     */
    static ExtractedBundle extractAndVerifyZip(Path zipFile, Path extractDir) throws IOException {
        Files.createDirectories(extractDir);
        Path normalizedRoot = extractDir.toAbsolutePath().normalize();

        int entryCount = 0;
        long totalUncompressed = 0L;
        Set<String> seenEntries = new HashSet<>();
        Map<String, Path> extractedFiles = new HashMap<>();
        Map<String, String> actualSha256 = new HashMap<>();
        Map<String, Long> actualSize = new HashMap<>();
        byte[] manifestBytes = null;

        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(zipFile))) {
            ZipEntry entry;
            byte[] buf = new byte[64 * 1024];
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw new IOException("备份包内文件数量超过安全上限（" + MAX_ZIP_ENTRIES + "）");
                }
                String rawName = entry.getName();
                if (entry.isDirectory()) {
                    // 目录条目同样必须通过路径安全校验，防止恶意目录穿越
                    validateZipEntrySyntax(rawName, true);
                    zis.closeEntry();
                    continue;
                }

                String cleanPath = validateAllowedEntryPath(rawName);
                if (!seenEntries.add(cleanPath)) {
                    throw new IOException("备份包内存在重复条目: " + cleanPath);
                }

                if (BackupModels.MANIFEST_ENTRY.equals(cleanPath)) {
                    manifestBytes = readBoundedBytes(zis, 4 * 1024 * 1024);
                    totalUncompressed += manifestBytes.length;
                    if (totalUncompressed > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                        throw new IOException("备份包解压后总体积超过安全上限");
                    }
                    zis.closeEntry();
                    continue;
                }

                Path target = resolveInside(normalizedRoot, cleanPath);
                Files.createDirectories(target.getParent());

                MessageDigest digest = newSha256();
                long entryBytes = 0L;
                try (OutputStream out = Files.newOutputStream(target)) {
                    int n;
                    while ((n = zis.read(buf)) >= 0) {
                        if (n > 0) {
                            entryBytes += n;
                            totalUncompressed += n;
                            if (entryBytes > MAX_SINGLE_ENTRY_BYTES) {
                                throw new IOException("备份包内单个文件体积超过安全上限: " + cleanPath);
                            }
                            if (totalUncompressed > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                                throw new IOException("备份包解压后总体积超过安全上限");
                            }
                            digest.update(buf, 0, n);
                            out.write(buf, 0, n);
                        }
                    }
                }
                extractedFiles.put(cleanPath, target);
                actualSize.put(cleanPath, entryBytes);
                actualSha256.put(cleanPath, HexFormat.of().formatHex(digest.digest()));
                zis.closeEntry();
            }
        }

        if (manifestBytes == null || manifestBytes.length == 0) {
            throw new IOException("备份包缺少根目录 manifest.json，不是有效的择栖备份包");
        }

        BackupManifest manifest;
        try {
            manifest = MAPPER.readValue(manifestBytes, BackupManifest.class);
        } catch (IOException e) {
            throw new IOException("备份包 manifest.json 格式无效: " + e.getMessage(), e);
        }
        if (manifest == null || manifest.getSchemaVersion() != BackupModels.SUPPORTED_SCHEMA_VERSION) {
            throw new IOException("不支持的备份包清单格式版本（schemaVersion="
                    + (manifest != null ? manifest.getSchemaVersion() : "null") + "）");
        }
        if (manifest.getFiles() == null || manifest.getFiles().isEmpty()) {
            throw new IOException("备份包 manifest.json 未声明任何文件");
        }

        Set<String> declaredPaths = new HashSet<>();
        boolean hasDb = false;
        long verifiedTotalBytes = 0L;
        for (ManifestFileEntry item : manifest.getFiles()) {
            if (item == null || item.getPath() == null) {
                throw new IOException("manifest.json 包含空文件条目");
            }
            String p = validateAllowedEntryPath(item.getPath());
            if (BackupModels.MANIFEST_ENTRY.equals(p)) {
                throw new IOException("manifest.json 不应包含自身条目");
            }
            if (!declaredPaths.add(p)) {
                throw new IOException("manifest.json 包含重复文件声明: " + p);
            }
            if (!extractedFiles.containsKey(p)) {
                throw new IOException("备份包缺失 manifest.json 声明的文件: " + p);
            }
            long expectedSize = item.getSize();
            long gotSize = actualSize.getOrDefault(p, -1L);
            if (expectedSize < 0 || gotSize != expectedSize) {
                throw new IOException("文件体积校验失败（疑似损坏或被篡改）: " + p);
            }
            String expectedHash = item.getSha256() != null ? item.getSha256().trim().toLowerCase(Locale.ROOT) : "";
            String gotHash = actualSha256.getOrDefault(p, "");
            if (expectedHash.length() != 64 || !expectedHash.equals(gotHash)) {
                throw new IOException("文件 SHA-256 校验不匹配（疑似损坏或被篡改）: " + p);
            }
            verifiedTotalBytes += gotSize;
            if (BackupModels.DB_ENTRY.equals(p)) {
                hasDb = true;
            }
        }

        if (!hasDb) {
            throw new IOException("备份包缺少核心数据库文件 db/zeqi.db");
        }
        if (!declaredPaths.equals(extractedFiles.keySet())) {
            throw new IOException("备份包包含未在 manifest.json 登记的额外文件，已拒绝恢复");
        }

        return new ExtractedBundle(manifest, extractedFiles, verifiedTotalBytes);
    }

    static String validateAllowedEntryPath(String rawName) throws IOException {
        String clean = validateZipEntrySyntax(rawName, false);
        if (BackupModels.MANIFEST_ENTRY.equals(clean)
                || BackupModels.DB_ENTRY.equals(clean)
                || clean.startsWith("resumes/")
                || clean.startsWith("boss/resume/")
                || clean.startsWith("intel-images/")) {
            return clean;
        }
        throw new IOException("备份包包含不在允许白名单内的非法路径: " + rawName);
    }

    static String validateZipEntrySyntax(String rawName, boolean allowTrailingSlash) throws IOException {
        if (rawName == null || rawName.isBlank()) {
            throw new IOException("备份包包含空路径条目");
        }
        if (rawName.indexOf('\0') >= 0 || rawName.contains("\\") || rawName.contains(":")) {
            throw new IOException("检测到非法路径字符（防 Zip Slip）: " + rawName);
        }
        if (rawName.startsWith("/") || rawName.startsWith("~")) {
            throw new IOException("检测到绝对路径条目（防 Zip Slip）: " + rawName);
        }
        String check = (allowTrailingSlash && rawName.endsWith("/"))
                ? rawName.substring(0, rawName.length() - 1)
                : rawName;
        if (check.isEmpty()) {
            return rawName;
        }
        String[] segments = check.split("/", -1);
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new IOException("检测到目录穿越或非法段（防 Zip Slip）: " + rawName);
            }
        }
        return check;
    }

    static Path resolveInside(Path root, String relativeForwardSlashPath) throws IOException {
        Path resolved = root.resolve(relativeForwardSlashPath).toAbsolutePath().normalize();
        if (!resolved.startsWith(root) || resolved.equals(root)) {
            throw new IOException("目标路径越界（防 Zip Slip）: " + relativeForwardSlashPath);
        }
        return resolved;
    }

    static String sha256Hex(Path file) throws IOException {
        MessageDigest digest = newSha256();
        try (InputStream in = new DigestInputStream(Files.newInputStream(file), digest)) {
            byte[] buf = new byte[64 * 1024];
            while (in.read(buf) >= 0) {
                // streaming digest
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static byte[] readBoundedBytes(InputStream in, int maxBytes) throws IOException {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (baos.size() + n > maxBytes) {
                throw new IOException("manifest.json 体积超过安全上限");
            }
            baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }

    private static MessageDigest newSha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("JVM 缺少 SHA-256 摘要实现", e);
        }
    }
}

package com.devknowledge.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.UUID;

/**
 * 原始文件存储服务
 * 将上传的原始文件持久化到磁盘，用于文档解析重试。
 * 所有读写与删除操作均对文件名与路径进行规范化越界校验，防止路径穿越。
 */
@Slf4j
@Service
public class RawFileStorageService {

    @Value("${kb.raw-file.storage-path:raw_files}")
    private String storageBasePath;

    /**
     * 存储原始文件到磁盘
     * 目录结构：raw_files/{kbId}/{docId}/{sanitizedFilename}
     */
    public void store(UUID kbId, UUID docId, String filename, byte[] content) throws IOException {
        Path filePath = resolveSafeFilePath(kbId, docId, filename);
        Path dir = filePath.getParent();
        Files.createDirectories(dir);
        Files.write(filePath, content);
        log.info("存储原始文件: {} ({} bytes)", filePath, content.length);
    }

    /**
     * 读取原始文件
     */
    public byte[] read(UUID kbId, UUID docId, String filename) throws IOException {
        Path filePath = resolveSafeFilePath(kbId, docId, filename);
        if (!Files.exists(filePath)) {
            throw new IOException("原始文件不存在: " + filePath);
        }
        return Files.readAllBytes(filePath);
    }

    /**
     * 删除原始文件目录
     * 删除后如果父目录（kbId 目录）为空，也一并删除
     */
    public void delete(UUID kbId, UUID docId) {
        if (kbId == null || docId == null) {
            throw new IllegalArgumentException("kbId 与 docId 不能为空");
        }
        Path baseDir = resolveBaseDir();
        Path kbDir = resolveKbDir(baseDir, kbId);
        Path docDir = kbDir.resolve(docId.toString()).toAbsolutePath().normalize();
        if (!docDir.startsWith(kbDir) || !docDir.startsWith(baseDir) || docDir.equals(kbDir)) {
            throw new IllegalArgumentException("非法的文档存储路径");
        }
        try {
            if (Files.exists(docDir)) {
                deleteRecursively(docDir);
                log.info("删除原始文件目录: {}", docDir);

                // 如果 kbId 目录为空，也删除
                if (Files.exists(kbDir) && isDirectoryEmpty(kbDir)) {
                    Files.delete(kbDir);
                    log.info("删除空的知识库文件目录: {}", kbDir);
                }
            }
        } catch (IOException e) {
            log.warn("删除原始文件目录失败: {}", e.getMessage());
        }
    }

    /**
     * 删除整个知识库对应的原始文件目录 raw_files/{kbId}。
     * 校验目标目录严格位于存储根目录内；目录不存在时静默返回不报错。
     */
    public void deleteKbDirectory(UUID kbId) {
        if (kbId == null) {
            throw new IllegalArgumentException("kbId 不能为空");
        }
        Path baseDir = resolveBaseDir();
        Path kbDir = resolveKbDir(baseDir, kbId);
        if (!Files.exists(kbDir)) {
            return;
        }
        try {
            deleteRecursively(kbDir);
            log.info("删除知识库原始文件目录: {}", kbDir);
        } catch (IOException e) {
            log.warn("删除知识库原始文件目录失败: {}", e.getMessage());
        }
    }

    /**
     * 检查原始文件是否存在
     */
    public boolean exists(UUID kbId, UUID docId, String filename) {
        Path filePath = resolveSafeFilePath(kbId, docId, filename);
        return Files.exists(filePath);
    }

    /**
     * 校验并清洗上传文件名（供上传入库前预检与磁盘落盘共用）：
     * 1. 拒绝 null、空白、包含 NUL 字节或包含 ".." 的非法名；
     * 2. 剥离 Unix (/) 与 Windows (\) 路径段，仅保留最终文件名；
     * 3. 拒绝清洗后为空、"." 或 ".." 的名称。
     */
    public static String validateAndSanitizeFilename(String filename) {
        if (filename == null || filename.isBlank()) {
            throw new IllegalArgumentException("文件名不能为空");
        }
        if (filename.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("文件名包含非法字符");
        }
        if (filename.contains("..")) {
            throw new IllegalArgumentException("文件名不允许包含路径穿越片段(..)");
        }

        String trimmed = filename.trim();
        int lastSeparator = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        String baseName = lastSeparator >= 0 ? trimmed.substring(lastSeparator + 1) : trimmed;
        baseName = baseName.trim();

        if (baseName.isEmpty() || ".".equals(baseName) || "..".equals(baseName)) {
            throw new IllegalArgumentException("文件名无效");
        }
        return baseName;
    }

    private String sanitizeFilename(String filename) {
        return validateAndSanitizeFilename(filename);
    }

    private Path resolveBaseDir() {
        if (storageBasePath == null || storageBasePath.isBlank()) {
            throw new IllegalStateException("未配置原始文件存储根目录");
        }
        return Path.of(storageBasePath).toAbsolutePath().normalize();
    }

    private Path resolveKbDir(Path baseDir, UUID kbId) {
        Path kbDir = baseDir.resolve(kbId.toString()).toAbsolutePath().normalize();
        if (!kbDir.startsWith(baseDir) || kbDir.equals(baseDir)) {
            throw new IllegalArgumentException("非法的知识库存储路径");
        }
        return kbDir;
    }

    private Path resolveSafeFilePath(UUID kbId, UUID docId, String filename) {
        if (kbId == null || docId == null) {
            throw new IllegalArgumentException("kbId 与 docId 不能为空");
        }
        String safeName = sanitizeFilename(filename);
        Path baseDir = resolveBaseDir();
        Path kbDir = resolveKbDir(baseDir, kbId);
        Path docDir = kbDir.resolve(docId.toString()).toAbsolutePath().normalize();
        Path target = docDir.resolve(safeName).toAbsolutePath().normalize();

        if (!docDir.startsWith(baseDir)
                || !target.startsWith(docDir)
                || !target.startsWith(baseDir)
                || target.equals(docDir)) {
            throw new IllegalArgumentException("非法文件路径，禁止路径穿越");
        }
        return target;
    }

    private void deleteRecursively(Path dir) throws IOException {
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder())
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException e) {
                            log.warn("删除文件失败: {}, reason={}", path, e.getMessage());
                        }
                    });
        }
    }

    /**
     * 检查目录是否为空
     */
    private boolean isDirectoryEmpty(Path dir) throws IOException {
        try (var stream = Files.list(dir)) {
            return stream.findFirst().isEmpty();
        }
    }
}

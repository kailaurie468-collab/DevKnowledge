package com.devknowledge.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("RawFileStorageService - 路径穿越防护与知识库目录删除")
class RawFileStorageTraversalTest {

    private RawFileStorageService storageService;

    @TempDir
    Path tempDir;

    private final UUID kbId = UUID.randomUUID();
    private final UUID docId = UUID.randomUUID();

    @BeforeEach
    void setUp() throws Exception {
        storageService = new RawFileStorageService();
        Field field = RawFileStorageService.class.getDeclaredField("storageBasePath");
        field.setAccessible(true);
        field.set(storageService, tempDir.toString());
    }

    @Nested
    @DisplayName("路径穿越与非法文件名拦截")
    class PathTraversalBlocking {

        @ParameterizedTest
        @ValueSource(strings = {
                "../escape.txt",
                "../../etc/passwd",
                "..\\..\\windows\\win.ini",
                "sub/../../escape.md",
                "..",
                ".",
                "",
                "   ",
                "/",
                "\\",
                "folder/",
                "folder\\"
        })
        @DisplayName("store / read / exists 全部拒绝路径穿越与空文件名")
        void rejectTraversalAndEmptyFilenames(String badName) {
            assertThatThrownBy(() -> storageService.store(kbId, docId, badName, "payload".getBytes()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> storageService.read(kbId, docId, badName))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> storageService.exists(kbId, docId, badName))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("拒绝 null 文件名与包含 NUL 字节的文件名")
        void rejectNullAndNulByteFilename() {
            assertThatThrownBy(() -> storageService.store(kbId, docId, null, "x".getBytes()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> storageService.store(kbId, docId, "doc.md\0.png", "x".getBytes()))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("自动剥离合法路径前缀（Unix / 与 Windows \\），安全落盘至文档目录内")
        void stripLegitimatePathPrefixesSafely() throws IOException {
            byte[] content = "hello safe content".getBytes();
            storageService.store(kbId, docId, "C:\\Users\\alice\\docs\\guide.md", content);

            Path expected = tempDir.resolve(kbId.toString()).resolve(docId.toString()).resolve("guide.md");
            assertThat(Files.exists(expected)).isTrue();
            assertThat(storageService.read(kbId, docId, "/tmp/nested/guide.md")).isEqualTo(content);
            assertThat(storageService.exists(kbId, docId, "guide.md")).isTrue();
        }
    }

    @Nested
    @DisplayName("deleteKbDirectory 知识库目录级联删除")
    class DeleteKbDirectory {

        @Test
        @DisplayName("递归删除目标 kbId 下全部文档目录且不影响其他知识库")
        void deleteTargetKbDirectoryOnly() throws IOException {
            UUID otherKbId = UUID.randomUUID();
            UUID docId2 = UUID.randomUUID();

            storageService.store(kbId, docId, "a.md", "doc a".getBytes());
            storageService.store(kbId, docId2, "b.pdf", "doc b".getBytes());
            storageService.store(otherKbId, docId, "keep.md", "keep".getBytes());

            storageService.deleteKbDirectory(kbId);

            assertThat(Files.exists(tempDir.resolve(kbId.toString()))).isFalse();
            assertThat(storageService.exists(otherKbId, docId, "keep.md")).isTrue();
        }

        @Test
        @DisplayName("目标知识库目录不存在时静默返回不抛异常")
        void silentlyIgnoreMissingKbDirectory() {
            assertThatCode(() -> storageService.deleteKbDirectory(UUID.randomUUID()))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("kbId 为 null 时抛出 IllegalArgumentException")
        void rejectNullKbId() {
            assertThatThrownBy(() -> storageService.deleteKbDirectory(null))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}

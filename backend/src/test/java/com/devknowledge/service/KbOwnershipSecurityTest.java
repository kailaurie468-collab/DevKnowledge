package com.devknowledge.service;

import com.devknowledge.dto.KbChunkSearchResult;
import com.devknowledge.mapper.KbChunkMapper;
import com.devknowledge.mapper.KbDocumentMapper;
import com.devknowledge.mapper.KnowledgeBaseMapper;
import com.devknowledge.model.KbDocument;
import com.devknowledge.model.KnowledgeBase;
import com.devknowledge.security.EncryptionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("KbService - 知识库归属权校验与防越权安全测试")
class KbOwnershipSecurityTest {

    @Mock
    private KnowledgeBaseMapper kbMapper;
    @Mock
    private KbDocumentMapper docMapper;
    @Mock
    private FileParserService fileParserService;
    @Mock
    private EmbeddingService embeddingService;
    @Mock
    private EmbeddingConfigService embeddingConfigService;
    @Mock
    private EmbeddingUsageService embeddingUsageService;
    @Mock
    private KbChunkMapper chunkMapper;
    @Mock
    private MarkdownChunker markdownChunker;
    @Mock
    private RawFileStorageService rawFileStorageService;
    @Mock
    private JiebaSegmenter jiebaSegmenter;
    @Mock
    private RrfRanker rrfRanker;
    @Mock
    private RerankerService rerankerService;
    @Mock
    private RerankerConfigService rerankerConfigService;
    @Mock
    private EncryptionService encryptionService;

    @InjectMocks
    private KbService kbService;

    private UUID ownerId;
    private UUID attackerId;
    private UUID kbId;
    private UUID docId;
    private KnowledgeBase ownerKb;
    private KbDocument ownerDoc;

    @BeforeEach
    void setUp() {
        ownerId = UUID.randomUUID();
        attackerId = UUID.randomUUID();
        kbId = UUID.randomUUID();
        docId = UUID.randomUUID();

        ownerKb = new KnowledgeBase();
        ownerKb.setId(kbId);
        ownerKb.setUserId(ownerId);
        ownerKb.setName("Owner KB");
        ownerKb.setEmbeddingModel("text-embedding-3-small");

        ownerDoc = new KbDocument();
        ownerDoc.setId(docId);
        ownerDoc.setKbId(kbId);
        ownerDoc.setFilename("secret.md");
        ownerDoc.setFileType("md");
        ownerDoc.setStatus("error");
    }

    @Nested
    @DisplayName("requireKbOwnership")
    class RequireOwnershipTests {

        @Test
        @DisplayName("归属人校验通过")
        void allowsOwner() {
            when(kbMapper.selectById(kbId)).thenReturn(ownerKb);
            assertThatCode(() -> kbService.requireKbOwnership(kbId, ownerId))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("跨用户校验抛出 AccessDeniedException")
        void rejectsOtherUser() {
            when(kbMapper.selectById(kbId)).thenReturn(ownerKb);
            assertThatThrownBy(() -> kbService.requireKbOwnership(kbId, attackerId))
                    .isInstanceOf(AccessDeniedException.class);
        }

        @Test
        @DisplayName("知识库不存在抛出 AccessDeniedException")
        void rejectsMissingKb() {
            when(kbMapper.selectById(kbId)).thenReturn(null);
            assertThatThrownBy(() -> kbService.requireKbOwnership(kbId, ownerId))
                    .isInstanceOf(AccessDeniedException.class);
        }

        @Test
        @DisplayName("userId 或 kbId 为 null 时抛出 AccessDeniedException")
        void rejectsNullArguments() {
            assertThatThrownBy(() -> kbService.requireKbOwnership(kbId, null))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> kbService.requireKbOwnership(null, ownerId))
                    .isInstanceOf(AccessDeniedException.class);
        }
    }

    @Nested
    @DisplayName("跨用户横向越权拦截（IDOR）")
    class CrossUserIdorTests {

        @Test
        @DisplayName("uploadDocument 拦截跨用户上传且不落库")
        void uploadDocumentDenied() {
            when(kbMapper.selectById(kbId)).thenReturn(ownerKb);

            assertThatThrownBy(() -> kbService.uploadDocument(
                    attackerId, kbId, "evil.md", 10, "malicious".getBytes(), null, null).block())
                    .isInstanceOf(AccessDeniedException.class);

            verify(docMapper, never()).insert(any(KbDocument.class));
        }

        @Test
        @DisplayName("getDocuments 拦截跨用户列表读取")
        void getDocumentsDenied() {
            when(kbMapper.selectById(kbId)).thenReturn(ownerKb);

            assertThatThrownBy(() -> kbService.getDocuments(attackerId, kbId).block())
                    .isInstanceOf(AccessDeniedException.class);

            verify(docMapper, never()).selectList(any());
        }

        @Test
        @DisplayName("getKb 拦截跨用户读取知识库详情")
        void getKbDenied() {
            when(kbMapper.selectById(kbId)).thenReturn(ownerKb);

            assertThatThrownBy(() -> kbService.getKb(kbId, attackerId).block())
                    .isInstanceOf(AccessDeniedException.class);
        }

        @Test
        @DisplayName("searchKb 拦截跨用户关键词搜索")
        void searchKbDenied() {
            when(kbMapper.selectById(kbId)).thenReturn(ownerKb);

            assertThatThrownBy(() -> kbService.searchKb(attackerId, kbId, "secret").block())
                    .isInstanceOf(AccessDeniedException.class);

            verify(docMapper, never()).selectList(any());
        }

        @Test
        @DisplayName("searchByBm25 拦截跨用户 BM25 检索")
        void searchByBm25Denied() {
            when(kbMapper.selectById(kbId)).thenReturn(ownerKb);

            assertThatThrownBy(() -> kbService.searchByBm25(attackerId, kbId, "secret", 5).block())
                    .isInstanceOf(AccessDeniedException.class);

            verify(chunkMapper, never()).searchByBm25(any(), anyString(), anyInt());
        }

        @Test
        @DisplayName("searchKbVector 拦截跨用户混合向量检索")
        void searchKbVectorDenied() {
            when(kbMapper.selectById(kbId)).thenReturn(ownerKb);

            assertThatThrownBy(() -> kbService.searchKbVector(attackerId, kbId, "secret", 5).block())
                    .isInstanceOf(AccessDeniedException.class);

            verify(chunkMapper, never()).searchByBm25(any(), anyString(), anyInt());
            verify(chunkMapper, never()).searchByVector(any(), anyString(), anyInt());
        }

        @Test
        @DisplayName("searchKbVectorWithStats 拦截跨用户检索")
        void searchKbVectorWithStatsDenied() {
            when(kbMapper.selectById(kbId)).thenReturn(ownerKb);

            assertThatThrownBy(() -> kbService.searchKbVectorWithStats(attackerId, kbId, "secret", 5).block())
                    .isInstanceOf(AccessDeniedException.class);

            verify(embeddingConfigService, never()).getActiveConfig(any());
        }

        @Test
        @DisplayName("reindexBm25 拦截跨用户索引重建")
        void reindexBm25Denied() {
            when(kbMapper.selectById(kbId)).thenReturn(ownerKb);

            assertThatThrownBy(() -> kbService.reindexBm25(attackerId, kbId).block())
                    .isInstanceOf(AccessDeniedException.class);

            verify(chunkMapper, never()).selectList(any());
        }

        @Test
        @DisplayName("retryDocument 拦截跨用户重试且不读原始文件")
        void retryDocumentDenied() {
            when(docMapper.selectById(docId)).thenReturn(ownerDoc);
            when(kbMapper.selectById(kbId)).thenReturn(ownerKb);

            assertThatThrownBy(() -> kbService.retryDocument(docId, attackerId).block())
                    .isInstanceOf(AccessDeniedException.class);

            verify(chunkMapper, never()).delete(any());
        }

        @Test
        @DisplayName("deleteDocument 拦截跨用户删除")
        void deleteDocumentDenied() {
            when(docMapper.selectById(docId)).thenReturn(ownerDoc);
            when(kbMapper.selectById(kbId)).thenReturn(ownerKb);

            assertThatThrownBy(() -> kbService.deleteDocument(docId, attackerId).block())
                    .isInstanceOf(AccessDeniedException.class);

            verify(chunkMapper, never()).delete(any());
            verify(docMapper, never()).deleteById(any(UUID.class));
        }

        @Test
        @DisplayName("deleteKb 拦截跨用户删除知识库且不删磁盘目录")
        void deleteKbDenied() {
            when(kbMapper.selectById(kbId)).thenReturn(ownerKb);

            assertThatThrownBy(() -> kbService.deleteKb(kbId, attackerId).block())
                    .isInstanceOf(AccessDeniedException.class);

            verify(kbMapper, never()).deleteById(any(UUID.class));
            verify(rawFileStorageService, never()).deleteKbDirectory(any());
        }
    }

    @Nested
    @DisplayName("删库级联与回退检索去重键")
    class CleanupAndFallbackTests {

        @Test
        @DisplayName("归属人删除知识库时同步清理原始文件目录")
        void deleteKbCleansRawDirectory() {
            when(kbMapper.selectById(kbId)).thenReturn(ownerKb);

            kbService.deleteKb(kbId, ownerId).block();

            verify(kbMapper).deleteById(kbId);
            verify(rawFileStorageService).deleteKbDirectory(kbId);
        }

        @Test
        @DisplayName("删除不存在的知识库抛出 NoSuchElementException")
        void deleteMissingKbThrowsNotFound() {
            when(kbMapper.selectById(kbId)).thenReturn(null);

            assertThatThrownBy(() -> kbService.deleteKb(kbId, ownerId).block())
                    .isInstanceOf(NoSuchElementException.class);
        }

        @Test
        @DisplayName("Embedding 未配置回退检索时为每条结果赋予 doc.getId() 作为唯一去重 id")
        @SuppressWarnings("unchecked")
        void fallbackSearchAssignsUniqueDocIds() {
            UUID docId1 = UUID.randomUUID();
            UUID docId2 = UUID.randomUUID();
            KbDocument doc1 = new KbDocument();
            doc1.setId(docId1);
            doc1.setFilename("a.md");
            doc1.setContent("content alpha");
            KbDocument doc2 = new KbDocument();
            doc2.setId(docId2);
            doc2.setFilename("b.md");
            doc2.setContent("content beta");

            when(kbMapper.selectById(kbId)).thenReturn(ownerKb);
            when(jiebaSegmenter.buildOrTsQuery("alpha")).thenReturn("");
            when(embeddingConfigService.getActiveConfig(ownerId)).thenReturn(null);
            when(docMapper.selectList(any())).thenReturn(List.of(doc1, doc2));
            when(rerankerConfigService.getActiveConfig(ownerId)).thenReturn(null);
            when(rrfRanker.merge(anyList(), anyList(), eq(60), eq(5), any()))
                    .thenAnswer(inv -> inv.getArgument(1));

            KbService.HybridSearchOutcome outcome =
                    kbService.searchKbVectorWithStats(ownerId, kbId, "alpha", 5).block();

            assertThat(outcome).isNotNull();
            ArgumentCaptor<List<KbChunkSearchResult>> vectorCaptor = ArgumentCaptor.forClass(List.class);
            verify(rrfRanker).merge(anyList(), vectorCaptor.capture(), eq(60), eq(5), any());
            assertThat(vectorCaptor.getValue())
                    .extracting(KbChunkSearchResult::getId)
                    .containsExactly(docId1, docId2);
        }

        @Test
        @DisplayName("B11：searchKb 空白查询直接返回空列表，非空查询转义 % / _ / \\ 通配符")
        void searchKbSkipsBlankQueryAndEscapesLikeWildcards() {
            when(kbMapper.selectById(kbId)).thenReturn(ownerKb);

            assertThat(kbService.searchKb(ownerId, kbId, null).block()).isEmpty();
            assertThat(kbService.searchKb(ownerId, kbId, "   ").block()).isEmpty();
            verify(docMapper, never()).searchReadyDocumentsPreview(any(), anyString(), anyInt());

            KbDocument hit = new KbDocument();
            hit.setId(docId);
            hit.setFilename("wildcard.md");
            when(docMapper.searchReadyDocumentsPreview(kbId, "%100\\%\\_a\\\\b%", 20))
                    .thenReturn(List.of(hit));

            List<KbDocument> results = kbService.searchKb(ownerId, kbId, " 100%_a\\b ").block();
            assertThat(results).hasSize(1);
            verify(docMapper).searchReadyDocumentsPreview(kbId, "%100\\%\\_a\\\\b%", 20);
        }
    }
}

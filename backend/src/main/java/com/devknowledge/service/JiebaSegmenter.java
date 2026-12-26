package com.devknowledge.service;

import com.devknowledge.service.search.UnifiedTextPreprocessor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 中文与代码分词门面组件（向后兼容历史注入点）
 * <p>
 * 内部 100% 委托给全局唯一的 {@link UnifiedTextPreprocessor} 单例执行分词、符号转写、
 * 代码双轨拆分与 tsquery 安全构造，彻底杜绝全仓重复 {@code new com.huaban.analysis.jieba.JiebaSegmenter()}。
 */
@Component
public class JiebaSegmenter {

    private final UnifiedTextPreprocessor preprocessor;

    @Autowired
    public JiebaSegmenter(UnifiedTextPreprocessor preprocessor) {
        this.preprocessor = preprocessor != null
                ? preprocessor
                : UnifiedTextPreprocessor.getSharedInstance();
    }

    /**
     * 兼容历史无参单测构造，底层共享同一 {@link UnifiedTextPreprocessor} 静态单例，零重复词典加载开销
     */
    public JiebaSegmenter() {
        this(UnifiedTextPreprocessor.getSharedInstance());
    }

    /**
     * 暴露底层统一预处理器（供 KbService 等在不改动既有构造签名的前提下获取双通道锚定与权重分词能力）
     */
    public UnifiedTextPreprocessor getPreprocessor() {
        return preprocessor;
    }

    /**
     * 分词并去停用词，返回空格分隔的 token 串（入库与查询共用同一管道）
     *
     * @param text 原始文本
     * @return 空格分隔的去重保序 token
     */
    public String segment(String text) {
        return preprocessor.segment(text);
    }

    /**
     * 构建 AND 语义的 tsquery 表达式：分词后用 &amp; 连接
     *
     * @param text 查询文本
     * @return tsquery 表达式
     */
    public String buildTsQuery(String text) {
        return preprocessor.buildTsQuery(text);
    }

    /**
     * 构建 OR 语义的 tsquery 表达式：分词后每个词项单引号安全转义并用 | 连接
     *
     * @param text 查询文本
     * @return tsquery 表达式，无有效词项时返回空串
     */
    public String buildOrTsQuery(String text) {
        return preprocessor.buildOrTsQuery(text);
    }

    /**
     * 构建双通道（核心词锚定 + 泛化 OR）tsquery 查询对
     */
    public UnifiedTextPreprocessor.TsQueryPair buildAnchorAndOrTsQueries(String text) {
        return preprocessor.buildAnchorAndOrTsQueries(text);
    }
}

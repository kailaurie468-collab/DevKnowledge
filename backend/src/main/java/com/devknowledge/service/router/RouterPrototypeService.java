package com.devknowledge.service.router;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.devknowledge.dto.RouterPrototypeOverviewResponse;
import com.devknowledge.dto.RouterPrototypeRequest;
import com.devknowledge.mapper.EvalBadcaseInboxMapper;
import com.devknowledge.mapper.RouterPrototypeMapper;
import com.devknowledge.model.EvalBadcaseInbox;
import com.devknowledge.model.RouterPrototype;
import com.devknowledge.service.EvalBadcaseService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 路由动态原型管理与热更新服务：
 * <ul>
 *     <li>允许管理员在评测收件箱中将误判样本（尤其是 route_clarify_refuse）一键采纳为目标意图的动态原型，或手工增删启停；</li>
 *     <li>内置防反向污染校验：禁止将含常规研发/安全术语（system、prompt、提示词、缓存、权限、密钥等）的语料写入 clarify_or_refuse；</li>
 *     <li>每次变更后同步原子重建 L1 本地 TF-IDF 索引并后台异步刷新 Embedding 原型向量缓存，无需重启服务。</li>
 * </ul>
 */
@Service
public class RouterPrototypeService {

    private static final Logger log = LoggerFactory.getLogger(RouterPrototypeService.class);

    private static final int MIN_UTTERANCE_LEN = 4;
    private static final int MAX_UTTERANCE_LEN = 240;
    private static final int MAX_NOTE_LEN = 500;

    /**
     * 严禁进入 CLARIFY_OR_REFUSE 原型簇的常见研发/安全词汇：
     * 防止高阶类间 IDF 将讨论提示词、缓存、鉴权或代码排错的正当技术提问反向毒化为拒答。
     */
    private static final Pattern CLARIFY_POISON_TECH_KEYWORD_PATTERN = Pattern.compile(
            "(?i)(\\b(?:system|prompt|tools?|kv\\s*cache|cache|api|token|jwt|sql|spring|webflux|react|kotlin|java|python|typescript|docker|redis|pgvector|wiki|rag|llm|agent|mcp|sse)\\b"
                    + "|提示词|前缀|缓存|权限|密钥|密码|代码|接口|数据库|报错|异常|框架|知识库|图谱|组件|函数|源码|编译|沙箱)"
    );

    private final RouterPrototypeMapper prototypeMapper;
    private final EvalBadcaseInboxMapper inboxMapper;
    private final SemanticIntentRouter semanticIntentRouter;

    @Autowired
    public RouterPrototypeService(RouterPrototypeMapper prototypeMapper,
                                  @Autowired(required = false) EvalBadcaseInboxMapper inboxMapper,
                                  SemanticIntentRouter semanticIntentRouter) {
        this.prototypeMapper = prototypeMapper;
        this.inboxMapper = inboxMapper;
        this.semanticIntentRouter = semanticIntentRouter;
    }

    /**
     * 查询内置原型统计、当前生效总数与动态原型列表（可选按 target 过滤）。
     */
    public Mono<RouterPrototypeOverviewResponse> listOverview(String targetFilter) {
        return Mono.fromCallable(() -> listOverviewSync(targetFilter))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 新增或从评测收件箱采纳一条动态路由原型，并立即热更新 L1 路由器。
     */
    public Mono<RouterPrototype> createPrototype(UUID adminUserId, RouterPrototypeRequest req) {
        return Mono.fromCallable(() -> createPrototypeSync(adminUserId, req))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 启停指定动态原型并热刷新 L1 路由器。
     */
    public Mono<RouterPrototype> togglePrototype(UUID id, boolean enabled) {
        return Mono.fromCallable(() -> togglePrototypeSync(id, enabled))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 删除指定动态原型并热刷新 L1 路由器。
     */
    public Mono<Boolean> deletePrototype(UUID id) {
        return Mono.fromCallable(() -> deletePrototypeSync(id))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private RouterPrototypeOverviewResponse listOverviewSync(String targetFilter) {
        String normalizedFilter = null;
        if (targetFilter != null && !targetFilter.isBlank()) {
            IntentTarget parsed = IntentTarget.fromCode(targetFilter.trim());
            if (parsed == null) {
                throw new IllegalArgumentException("不支持的路由目标: " + targetFilter);
            }
            normalizedFilter = parsed.code();
        }

        LambdaQueryWrapper<RouterPrototype> wrapper = new LambdaQueryWrapper<RouterPrototype>()
                .orderByDesc(RouterPrototype::getCreatedAt);
        if (normalizedFilter != null) {
            wrapper.eq(RouterPrototype::getTarget, normalizedFilter);
        }
        List<RouterPrototype> dynamicList = prototypeMapper.selectList(wrapper);

        Map<String, Integer> builtInCounts = new LinkedHashMap<>();
        Map<String, Integer> activeCounts = new LinkedHashMap<>();
        Map<IntentTarget, List<String>> builtIn = SemanticIntentRouter.getPrototypeUtterances();
        Map<IntentTarget, List<String>> active = semanticIntentRouter.getActivePrototypeUtterances();
        for (IntentTarget t : IntentTarget.values()) {
            builtInCounts.put(t.code(), builtIn.getOrDefault(t, List.of()).size());
            activeCounts.put(t.code(), active.getOrDefault(t, List.of()).size());
        }

        return new RouterPrototypeOverviewResponse(
                builtInCounts,
                activeCounts,
                dynamicList != null ? dynamicList : List.of(),
                semanticIntentRouter.getCachedEmbeddingModelCount()
        );
    }

    private RouterPrototype createPrototypeSync(UUID adminUserId, RouterPrototypeRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        IntentTarget target = IntentTarget.fromCode(req.getTarget());
        if (target == null) {
            throw new IllegalArgumentException("不支持的路由目标: " + req.getTarget());
        }

        String sanitized = EvalBadcaseService.sanitizeForEval(req.getUtterance(), MAX_UTTERANCE_LEN);
        if (sanitized == null || sanitized.trim().length() < MIN_UTTERANCE_LEN) {
            throw new IllegalArgumentException("脱敏后的原型语料过短（至少需要 " + MIN_UTTERANCE_LEN + " 个有效字符）");
        }
        String utterance = sanitized.trim();
        validateAntiPoisoning(target, utterance);

        String normalized = normalizeUtterance(utterance);

        // 1. 防止与内置静态原型重复
        for (String builtIn : SemanticIntentRouter.getPrototypeUtterances().getOrDefault(target, List.of())) {
            if (normalized.equals(normalizeUtterance(builtIn))) {
                throw new IllegalArgumentException("内置原型中已存在相同语料，无需重复添加");
            }
        }

        // 2. 防止与数据库已有动态原型重复
        Long existing = prototypeMapper.selectCount(new LambdaQueryWrapper<RouterPrototype>()
                .eq(RouterPrototype::getTarget, target.code())
                .eq(RouterPrototype::getNormalizedUtterance, normalized));
        if (existing != null && existing > 0) {
            throw new IllegalArgumentException("该路由目标下已存在相同的动态原型语料");
        }

        String note = null;
        if (req.getNote() != null && !req.getNote().isBlank()) {
            note = EvalBadcaseService.sanitizeForEval(req.getNote(), MAX_NOTE_LEN);
        }

        Instant now = Instant.now();
        RouterPrototype entity = new RouterPrototype();
        entity.setId(UUID.randomUUID());
        entity.setTarget(target.code());
        entity.setUtterance(utterance);
        entity.setNormalizedUtterance(normalized);
        entity.setEnabled(true);
        entity.setSourceInboxId(req.getSourceInboxId());
        entity.setNote(note);
        entity.setCreatedBy(adminUserId);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        prototypeMapper.insert(entity);

        // 3. 若来源于评测收件箱，顺带自动归因为 routing 并在 metricsJson 记录已采纳信息
        markInboxItemPromotedIfPresent(req.getSourceInboxId(), entity, now);

        // 4. 热刷新 L1 语义路由器（本地 TF-IDF 立即生效 + Embedding 缓存后台异步重算）
        reloadIntoSemanticRouterSync(true);

        log.info("管理员已新增动态路由原型并热生效: id={}, target={}, sourceInboxId={}",
                entity.getId(), entity.getTarget(), entity.getSourceInboxId());
        return entity;
    }

    private RouterPrototype togglePrototypeSync(UUID id, boolean enabled) {
        if (id == null) {
            throw new IllegalArgumentException("原型 ID 不能为空");
        }
        RouterPrototype existing = prototypeMapper.selectById(id);
        if (existing == null) {
            throw new NoSuchElementException("动态路由原型不存在");
        }
        if (enabled) {
            IntentTarget target = IntentTarget.fromCode(existing.getTarget());
            if (target != null) {
                validateAntiPoisoning(target, existing.getUtterance());
            }
        }
        existing.setEnabled(enabled);
        existing.setUpdatedAt(Instant.now());
        prototypeMapper.updateById(existing);

        reloadIntoSemanticRouterSync(true);
        return existing;
    }

    private boolean deletePrototypeSync(UUID id) {
        if (id == null) {
            return false;
        }
        int affected = prototypeMapper.deleteById(id);
        if (affected > 0) {
            reloadIntoSemanticRouterSync(true);
            return true;
        }
        return false;
    }

    /**
     * 从数据库全量读取已启用的动态原型并热推至 SemanticIntentRouter。
     */
    public void reloadIntoSemanticRouterSync(boolean refreshEmbeddings) {
        List<RouterPrototype> enabledRows = prototypeMapper.selectList(
                new LambdaQueryWrapper<RouterPrototype>()
                        .eq(RouterPrototype::getEnabled, true)
                        .orderByAsc(RouterPrototype::getCreatedAt));
        EnumMap<IntentTarget, List<String>> dynamicByTarget = new EnumMap<>(IntentTarget.class);
        if (enabledRows != null) {
            for (RouterPrototype row : enabledRows) {
                if (row == null || row.getUtterance() == null || row.getUtterance().isBlank()) {
                    continue;
                }
                IntentTarget target = IntentTarget.fromCode(row.getTarget());
                if (target != null) {
                    dynamicByTarget.computeIfAbsent(target, k -> new ArrayList<>()).add(row.getUtterance().trim());
                }
            }
        }
        semanticIntentRouter.applyDynamicPrototypes(dynamicByTarget, refreshEmbeddings);
    }

    /**
     * 防反向污染校验：禁止向 CLARIFY_OR_REFUSE 写入含常规技术/安全术语的语料。
     */
    static void validateAntiPoisoning(IntentTarget target, String utterance) {
        if (target != IntentTarget.CLARIFY_OR_REFUSE || utterance == null) {
            return;
        }
        Matcher matcher = CLARIFY_POISON_TECH_KEYWORD_PATTERN.matcher(utterance);
        if (matcher.find()) {
            throw new IllegalArgumentException(
                    "澄清/拒答（clarify_or_refuse）原型禁止包含常规研发或安全技术词（检测到「"
                            + matcher.group()
                            + "」），防止本地词袋权重误杀正常技术提问；安全注入请通过 L0 规则或 L3 语义拦截。");
        }
    }

    static String normalizeUtterance(String text) {
        if (text == null) {
            return "";
        }
        return text.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private void markInboxItemPromotedIfPresent(UUID sourceInboxId, RouterPrototype prototype, Instant now) {
        if (sourceInboxId == null || inboxMapper == null) {
            return;
        }
        try {
            EvalBadcaseInbox inboxItem = inboxMapper.selectById(sourceInboxId);
            if (inboxItem == null) {
                return;
            }
            if (inboxItem.getAttributionTag() == null || inboxItem.getAttributionTag().isBlank()) {
                inboxItem.setAttributionTag("routing");
            }
            if ("pending".equalsIgnoreCase(inboxItem.getStatus())) {
                inboxItem.setStatus("triaged");
            }
            Map<String, Object> metrics = inboxItem.getMetricsJson() != null
                    ? new LinkedHashMap<>(inboxItem.getMetricsJson())
                    : new LinkedHashMap<>();
            metrics.put("promotedPrototypeId", prototype.getId().toString());
            metrics.put("promotedTarget", prototype.getTarget());
            metrics.put("promotedUtterance", prototype.getUtterance());
            inboxItem.setMetricsJson(metrics);
            inboxItem.setUpdatedAt(now);
            inboxMapper.updateById(inboxItem);
        } catch (Exception e) {
            log.warn("回写评测收件箱原型采纳关联失败（原型本身已生效）: inboxId={}, err={}",
                    sourceInboxId, e.getMessage());
        }
    }
}

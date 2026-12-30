package com.devknowledge.service.inbox;

import java.util.UUID;

/**
 * 站内信封投递契约（跨模块共享接口，供大转盘发奖、后台通知等模块同步调用）。
 */
public interface EnvelopeDeliveryService {

    /**
     * 同步落库一封站内信封（需在 {@code boundedElastic} 或现有 JDBC 事务内调用），
     * 并在投递后异步触发实时未读推送（当 {@link EnvelopeDeliverRequest#isDeferWsPush()} 为 {@code true} 时仅落库不推送）。
     *
     * @param request 投递请求参数
     * @return 新建信封的 ID
     */
    UUID deliverEnvelopeSync(EnvelopeDeliverRequest request);

    /**
     * 为已落库信封调度 {@code inbox.new} 实时推送（在活跃事务内延迟至 {@code afterCommit} 执行）。
     * 配合 {@link EnvelopeDeliverRequest#isDeferWsPush()} 在 {@code PROPAGATION_NESTED} Savepoint 成功后由外层事务调用，
     * 避免 Savepoint 回滚后仍发出幽灵通知。
     *
     * @param envelopeId 已落库的信封 ID
     */
    default void scheduleWsPushAfterCommit(UUID envelopeId) {
        // 默认空实现以兼容仅实现 deliverEnvelopeSync 的测试桩
    }
}

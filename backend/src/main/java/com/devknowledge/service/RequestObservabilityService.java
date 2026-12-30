package com.devknowledge.service;

import com.devknowledge.mapper.ErrorReportMapper;
import com.devknowledge.mapper.RequestSpanMapper;
import com.devknowledge.mapper.RequestTraceMapper;
import com.devknowledge.mapper.UserFeedbackMapper;
import com.devknowledge.model.ErrorReport;
import com.devknowledge.model.RequestSpan;
import com.devknowledge.model.RequestTrace;
import com.devknowledge.model.UserFeedback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 请求观测、错误上报和用户反馈记录服务。
 * MyBatis 是阻塞式 ORM，所有数据库写入都放到 boundedElastic 线程执行；
 * 请求 trace + 批量 spans 写入使用单次短事务包裹，降低连接池与 WAL 提交开销。
 */
@Service
public class RequestObservabilityService {

    private static final Logger log = LoggerFactory.getLogger(RequestObservabilityService.class);
    /** 告警邮件正文附带的首屏脱敏堆栈上限字符数 */
    private static final int ERROR_MAIL_DETAIL_MAX_CHARS = 1200;

    private final RequestTraceMapper requestTraceMapper;
    private final RequestSpanMapper requestSpanMapper;
    private final ErrorReportMapper errorReportMapper;
    private final UserFeedbackMapper userFeedbackMapper;
    private final NotificationService notificationService;
    private final TransactionTemplate transactionTemplate;

    /** 保留 5 参构造兼容既有单元测试 */
    public RequestObservabilityService(
            RequestTraceMapper requestTraceMapper,
            RequestSpanMapper requestSpanMapper,
            ErrorReportMapper errorReportMapper,
            UserFeedbackMapper userFeedbackMapper,
            NotificationService notificationService) {
        this(requestTraceMapper, requestSpanMapper, errorReportMapper, userFeedbackMapper, notificationService, null);
    }

    @Autowired
    public RequestObservabilityService(
            RequestTraceMapper requestTraceMapper,
            RequestSpanMapper requestSpanMapper,
            ErrorReportMapper errorReportMapper,
            UserFeedbackMapper userFeedbackMapper,
            NotificationService notificationService,
            @Autowired(required = false) PlatformTransactionManager transactionManager) {
        this.requestTraceMapper = requestTraceMapper;
        this.requestSpanMapper = requestSpanMapper;
        this.errorReportMapper = errorReportMapper;
        this.userFeedbackMapper = userFeedbackMapper;
        this.notificationService = notificationService;
        this.transactionTemplate = transactionManager != null
                ? new TransactionTemplate(transactionManager)
                : null;
    }

    /**
     * 异步保存请求快照，不能让观测写库阻塞用户响应。
     */
    public void recordTrace(RequestTiming.Snapshot snapshot) {
        Mono.fromRunnable(() -> {
                    RequestTrace trace = new RequestTrace();
                    trace.setId(UUID.randomUUID());
                    trace.setRequestId(snapshot.requestId());
                    trace.setUserId(snapshot.userId());
                    trace.setMethod(snapshot.method());
                    trace.setPath(snapshot.path());
                    trace.setStatusCode(snapshot.statusCode());
                    trace.setOutcome(snapshot.outcome());
                    trace.setTotalMs(snapshot.totalMs());
                    trace.setFirstEventMs(snapshot.firstEventMs());
                    trace.setFirstTextMs(snapshot.firstTextMs());
                    trace.setErrorCode(snapshot.errorCode());
                    trace.setErrorSummary(snapshot.errorCode() == null
                            ? null
                            : SensitiveDataSanitizer.sanitize(snapshot.errorMessage()));
                    trace.setUserAgent(snapshot.userAgent());
                    trace.setClientVersion(snapshot.clientVersion());
                    trace.setCreatedAt(snapshot.createdAt());

                    List<RequestSpan> spans = new ArrayList<>(snapshot.spans().size());
                    for (RequestTiming.StageSnapshot stage : snapshot.spans()) {
                        RequestSpan span = new RequestSpan();
                        span.setId(UUID.randomUUID());
                        span.setRequestId(snapshot.requestId());
                        span.setStage(stage.stage());
                        span.setStatus(stage.status());
                        span.setDurationMs(stage.durationMs());
                        span.setCreatedAt(stage.createdAt());
                        spans.add(span);
                    }

                    // 4xx 鉴权/参数错误通常是预期业务结果，不自动发邮件；只上报有明确异常上下文的错误
                    ErrorReport errorReport = null;
                    if (snapshot.errorCode() != null
                            && ("ERROR".equals(snapshot.outcome()) || "TIMEOUT".equals(snapshot.outcome()))) {
                        errorReport = new ErrorReport();
                        errorReport.setId(UUID.randomUUID());
                        errorReport.setRequestId(snapshot.requestId());
                        errorReport.setUserId(snapshot.userId());
                        errorReport.setSource("BACKEND");
                        errorReport.setStage(lastStage(snapshot));
                        errorReport.setErrorType(snapshot.errorCode());
                        errorReport.setErrorSummary(SensitiveDataSanitizer.sanitize(snapshot.errorMessage()));
                        errorReport.setErrorDetail(SensitiveDataSanitizer.sanitizeDetail(snapshot.errorStackTrace()));
                        errorReport.setMethod(snapshot.method());
                        errorReport.setPath(snapshot.path());
                        errorReport.setAppVersion(snapshot.clientVersion());
                        errorReport.setUserAgent(snapshot.userAgent());
                        errorReport.setEnvironment("server");
                        errorReport.setDurationMs(snapshot.totalMs());
                        errorReport.setCreatedAt(snapshot.createdAt());
                    }

                    final ErrorReport reportToInsert = errorReport;
                    executeInTransaction(() -> {
                        requestTraceMapper.insert(trace);
                        if (!spans.isEmpty()) {
                            requestSpanMapper.insertBatch(spans);
                        }
                        if (reportToInsert != null) {
                            errorReportMapper.insert(reportToInsert);
                        }
                    });

                    // 邮件异步发送置于事务外，避免占用 JDBC 连接
                    if (reportToInsert != null) {
                        notificationService.sendAsync(
                                "DevKnowledge 错误上报 [BACKEND]",
                                buildErrorMail(reportToInsert));
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(
                        unused -> {
                        },
                        error -> log.warn("保存请求观测失败: requestId={}, reason={}",
                                snapshot.requestId(), error.getMessage()));
    }

    private void executeInTransaction(Runnable action) {
        if (transactionTemplate != null) {
            transactionTemplate.executeWithoutResult(status -> action.run());
        } else {
            action.run();
        }
    }

    /**
     * 保存错误记录并异步通知开发者。邮件失败不会影响接口响应。
     */
    public Mono<Void> reportError(ErrorReport report) {
        report.setErrorSummary(SensitiveDataSanitizer.sanitize(report.getErrorSummary()));
        report.setErrorDetail(SensitiveDataSanitizer.sanitizeDetail(report.getErrorDetail()));
        return Mono.fromRunnable(() -> errorReportMapper.insert(report))
                .subscribeOn(Schedulers.boundedElastic())
                .doOnSuccess(unused -> notificationService.sendAsync(
                        "DevKnowledge 错误上报 [" + report.getSource() + "]",
                        buildErrorMail(report)))
                .then();
    }

    private String lastStage(RequestTiming.Snapshot snapshot) {
        if (snapshot.spans().isEmpty()) {
            return null;
        }
        return snapshot.spans().get(snapshot.spans().size() - 1).stage();
    }

    /**
     * 保存用户反馈并异步发送到开发者邮箱。
     */
    public Mono<Void> submitFeedback(UserFeedback feedback) {
        feedback.setContent(SensitiveDataSanitizer.sanitize(feedback.getContent()));
        return Mono.fromRunnable(() -> userFeedbackMapper.insert(feedback))
                .subscribeOn(Schedulers.boundedElastic())
                .doOnSuccess(unused -> notificationService.sendAsync(
                        "DevKnowledge 用户反馈 [" + feedback.getFeedbackType() + "]",
                        buildFeedbackMail(feedback)))
                .then();
    }

    private String buildErrorMail(ErrorReport report) {
        return """
                requestId: %s
                source: %s
                stage: %s
                errorType: %s
                errorSummary: %s
                method: %s
                path: %s
                page: %s
                appVersion: %s
                environment: %s
                durationMs: %s
                errorDetail:
                %s
                """.formatted(
                safe(report.getRequestId()),
                safe(report.getSource()),
                safe(report.getStage()),
                safe(report.getErrorType()),
                safe(report.getErrorSummary()),
                safe(report.getMethod()),
                safe(report.getPath()),
                safe(report.getPage()),
                safe(report.getAppVersion()),
                safe(report.getEnvironment()),
                report.getDurationMs(),
                truncateForMail(report.getErrorDetail()));
    }

    private String truncateForMail(String detail) {
        if (detail == null || detail.isBlank()) {
            return "-";
        }
        String trimmed = detail.trim();
        if (trimmed.length() <= ERROR_MAIL_DETAIL_MAX_CHARS) {
            return trimmed;
        }
        return trimmed.substring(0, ERROR_MAIL_DETAIL_MAX_CHARS) + "\n... (堆栈已截断，完整内容请查看管理后台)";
    }

    private String buildFeedbackMail(UserFeedback feedback) {
        return """
                requestId: %s
                feedbackType: %s
                content: %s
                contact: %s
                page: %s
                """.formatted(
                safe(feedback.getRequestId()),
                safe(feedback.getFeedbackType()),
                safe(feedback.getContent()),
                safe(feedback.getContact()),
                safe(feedback.getPage()));
    }

    private String safe(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }
}

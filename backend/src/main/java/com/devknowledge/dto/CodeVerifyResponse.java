package com.devknowledge.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 后端受控静态代码校验响应（POST /api/demos/verify）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CodeVerifyResponse {

    /** 静态语法/类型编译校验是否通过（仅在未跳过且无 error 级诊断时为 true） */
    private boolean verified;

    /** 是否因运行环境缺失或不支持语言而优雅跳过（绝不抛 500） */
    private boolean skipped;

    /** 跳过原因（如 tsc_not_available / javac_not_available / tsc_timeout / tsc_busy / unsupported_language） */
    private String skipReason;

    /** 规范化后的语言标识（如 java / typescript / tsx / javascript / jsx） */
    private String language;

    /** 实际执行的校验器标识（如 javac / javaparser / tsc / none） */
    private String checker;

    /** 保留的真实诊断列表（语法错、类型不兼容、JSX 未闭合、高危禁词等） */
    @Builder.Default
    private List<Diagnostic> diagnostics = List.of();

    /** 非阻断告警信息 */
    @Builder.Default
    private List<String> warnings = List.of();

    /** 已过滤的外部框架/依赖缺包提示（不计为编译失败） */
    @Builder.Default
    private List<String> externalDependencyNotes = List.of();

    /** 本次校验总耗时（毫秒） */
    private long durationMs;

    /**
     * 单条精确到行列的编译器/静态分析诊断条目
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Diagnostic {

        /** 脱敏后的源文件名（仅文件名，不含宿主机临时目录路径） */
        private String file;

        /** 1-based 行号（无法定位时为 0） */
        private int line;

        /** 1-based 列号（无法定位时为 0） */
        private int column;

        /** 严重级别：error | warning | info */
        private String severity;

        /** 编译器或静态检查错误码（如 SYNTAX_ERROR / SECURITY_FORBIDDEN_API / TS2322） */
        private String code;

        /** 诊断详情 */
        private String message;
    }
}

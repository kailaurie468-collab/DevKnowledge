package com.devknowledge.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 后端受控静态代码校验请求（POST /api/demos/verify）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CodeVerifyRequest {

    /** 待校验源码（支持纯代码或包含语言围栏代码块的 Markdown，总大小上限 64 KB） */
    private String code;

    /** 目标编程语言（如 java / android / typescript / tsx / react / react-native / javascript / jsx） */
    private String language;

    /** 可选源文件名（必须符合语言白名单正则，禁止路径穿越字符） */
    private String filename;
}

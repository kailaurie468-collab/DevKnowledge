package com.devknowledge.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 前端公开读取的站内功能开关响应（GET /api/config/features）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PublicFeatureFlagsResponse {

    private boolean supportChatEnabled;

    private boolean inboxEnabled;

    private boolean luckyWheelEnabled;

    private boolean luckyWheelOnlyNewUsers;
}

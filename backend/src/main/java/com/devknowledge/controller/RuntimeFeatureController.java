package com.devknowledge.controller;

import com.devknowledge.dto.PublicFeatureFlagsResponse;
import com.devknowledge.service.config.RuntimeConfigReader;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 轻量公开功能开关接口：供前端按运行时动态配置刷新客服聊天、信封收件箱与幸运大转盘入口可见性，无需重新构建。
 */
@RestController
@RequestMapping("/api/config")
@RequiredArgsConstructor
public class RuntimeFeatureController {

    private final RuntimeConfigReader runtimeConfigReader;

    @GetMapping("/features")
    public Mono<ResponseEntity<PublicFeatureFlagsResponse>> getFeatureFlags() {
        PublicFeatureFlagsResponse flags = PublicFeatureFlagsResponse.builder()
                .supportChatEnabled(runtimeConfigReader.getBoolean("feature.support_chat.enabled", true))
                .inboxEnabled(runtimeConfigReader.getBoolean("feature.inbox.enabled", true))
                .luckyWheelEnabled(runtimeConfigReader.getBoolean("feature.lucky_wheel.enabled", true))
                .luckyWheelOnlyNewUsers(runtimeConfigReader.getBoolean("lucky_wheel.only_new_users", false))
                .build();
        return Mono.just(ResponseEntity.ok(flags));
    }
}

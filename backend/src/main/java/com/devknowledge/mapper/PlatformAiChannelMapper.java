package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.PlatformAiChannel;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.UUID;

@Mapper
public interface PlatformAiChannelMapper extends BaseMapper<PlatformAiChannel> {

    @ResultMap("mybatis-plus_PlatformAiChannel")
    @Select("""
            SELECT id, name, provider, base_url, encrypted_api_key, default_model, models,
                   max_tokens, enabled, is_default, created_at, updated_at
            FROM platform_ai_channels
            ORDER BY is_default DESC, enabled DESC, updated_at DESC
            """)
    List<PlatformAiChannel> listAllOrdered();

    @ResultMap("mybatis-plus_PlatformAiChannel")
    @Select("""
            SELECT id, name, provider, base_url, encrypted_api_key, default_model, models,
                   max_tokens, enabled, is_default, created_at, updated_at
            FROM platform_ai_channels
            WHERE enabled = TRUE
            ORDER BY is_default DESC, updated_at DESC
            LIMIT 1
            """)
    PlatformAiChannel findDefaultEnabledChannel();

    @Update("UPDATE platform_ai_channels SET is_default = FALSE, updated_at = NOW() WHERE is_default = TRUE")
    int clearDefaultFlag();

    @Select("""
            SELECT COUNT(*)
            FROM user_token_grants
            WHERE channel_id = #{channelId}::uuid
              AND status = 'ACTIVE'
              AND used_tokens < total_tokens
              AND (expires_at IS NULL OR expires_at > NOW())
            """)
    long countActiveGrantsByChannel(@Param("channelId") UUID channelId);
}

package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.dto.TokenGrantDtos.AdminTokenGrantRow;
import com.devknowledge.model.UserTokenGrant;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.UUID;

@Mapper
public interface UserTokenGrantMapper extends BaseMapper<UserTokenGrant> {

    /**
     * 原子累加已消耗 Token，并在原状态为 ACTIVE 且触达总额度时自动切换为 EXHAUSTED。
     * 不限制 WHERE status = 'ACTIVE'，确保并发流与 ReAct 多轮跨零点结算不丢账。
     */
    @Update("""
            UPDATE user_token_grants
            SET used_tokens = used_tokens + #{delta},
                status = CASE WHEN status = 'ACTIVE' AND used_tokens + #{delta} >= total_tokens THEN 'EXHAUSTED' ELSE status END,
                updated_at = NOW()
            WHERE id = #{grantId}::uuid
            """)
    int deductTokensAtomically(@Param("grantId") UUID grantId, @Param("delta") long delta);

    /**
     * 管理员追加赠送额度：若原状态为 EXHAUSTED 且追加后仍有余量（且未过期），自动恢复为 ACTIVE。
     */
    @Update("""
            UPDATE user_token_grants
            SET total_tokens = total_tokens + #{additionalTokens},
                status = CASE
                    WHEN status = 'EXHAUSTED'
                         AND (total_tokens + #{additionalTokens}) > used_tokens
                         AND (expires_at IS NULL OR expires_at > NOW())
                    THEN 'ACTIVE'
                    ELSE status
                END,
                updated_at = NOW()
            WHERE id = #{grantId}::uuid
            """)
    int topUpTokensAtomically(@Param("grantId") UUID grantId, @Param("additionalTokens") long additionalTokens);

    @Update("""
            UPDATE user_token_grants
            SET status = #{status},
                updated_at = NOW()
            WHERE id = #{grantId}::uuid
            """)
    int updateStatus(@Param("grantId") UUID grantId, @Param("status") String status);

    @Select("""
            <script>
            SELECT g.id,
                   g.user_id AS userId,
                   u.email AS userEmail,
                   u.display_name AS userDisplayName,
                   g.channel_id AS channelId,
                   c.name AS channelName,
                   c.provider AS channelProvider,
                   c.default_model AS channelDefaultModel,
                   g.name,
                   g.total_tokens AS totalTokens,
                   g.used_tokens AS usedTokens,
                   g.status,
                   g.source,
                   g.source_ref_id AS sourceRefId,
                   g.expires_at AS expiresAt,
                   g.note,
                   g.created_at AS createdAt,
                   g.updated_at AS updatedAt
            FROM user_token_grants g
            LEFT JOIN users u ON u.id = g.user_id
            LEFT JOIN platform_ai_channels c ON c.id = g.channel_id
            <where>
                <choose>
                    <when test="status == 'ACTIVE'">
                        AND g.status = 'ACTIVE'
                        AND g.used_tokens &lt; g.total_tokens
                        AND (g.expires_at IS NULL OR g.expires_at &gt; NOW())
                    </when>
                    <when test="status == 'EXPIRED'">
                        AND (
                            g.status = 'EXPIRED'
                            OR (g.status = 'ACTIVE' AND g.expires_at IS NOT NULL AND g.expires_at &lt;= NOW())
                        )
                    </when>
                    <when test="status == 'EXHAUSTED'">
                        AND (
                            g.status = 'EXHAUSTED'
                            OR (
                                g.status = 'ACTIVE'
                                AND g.used_tokens &gt;= g.total_tokens
                                AND (g.expires_at IS NULL OR g.expires_at &gt; NOW())
                            )
                        )
                    </when>
                    <when test="status == 'REVOKED'">
                        AND g.status = 'REVOKED'
                    </when>
                </choose>
                <if test="keywordPattern != null and keywordPattern != ''">
                    AND (
                        COALESCE(u.email, '') ILIKE #{keywordPattern} ESCAPE '\\'
                        OR COALESCE(u.display_name, '') ILIKE #{keywordPattern} ESCAPE '\\'
                        OR COALESCE(g.name, '') ILIKE #{keywordPattern} ESCAPE '\\'
                        OR COALESCE(c.name, '') ILIKE #{keywordPattern} ESCAPE '\\'
                    )
                </if>
            </where>
            ORDER BY g.created_at DESC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<AdminTokenGrantRow> listAdminGrants(
            @Param("status") String status,
            @Param("keywordPattern") String keywordPattern,
            @Param("limit") int limit,
            @Param("offset") int offset);

    @Select("""
            <script>
            SELECT COUNT(*)
            FROM user_token_grants g
            LEFT JOIN users u ON u.id = g.user_id
            LEFT JOIN platform_ai_channels c ON c.id = g.channel_id
            <where>
                <choose>
                    <when test="status == 'ACTIVE'">
                        AND g.status = 'ACTIVE'
                        AND g.used_tokens &lt; g.total_tokens
                        AND (g.expires_at IS NULL OR g.expires_at &gt; NOW())
                    </when>
                    <when test="status == 'EXPIRED'">
                        AND (
                            g.status = 'EXPIRED'
                            OR (g.status = 'ACTIVE' AND g.expires_at IS NOT NULL AND g.expires_at &lt;= NOW())
                        )
                    </when>
                    <when test="status == 'EXHAUSTED'">
                        AND (
                            g.status = 'EXHAUSTED'
                            OR (
                                g.status = 'ACTIVE'
                                AND g.used_tokens &gt;= g.total_tokens
                                AND (g.expires_at IS NULL OR g.expires_at &gt; NOW())
                            )
                        )
                    </when>
                    <when test="status == 'REVOKED'">
                        AND g.status = 'REVOKED'
                    </when>
                </choose>
                <if test="keywordPattern != null and keywordPattern != ''">
                    AND (
                        COALESCE(u.email, '') ILIKE #{keywordPattern} ESCAPE '\\'
                        OR COALESCE(u.display_name, '') ILIKE #{keywordPattern} ESCAPE '\\'
                        OR COALESCE(g.name, '') ILIKE #{keywordPattern} ESCAPE '\\'
                        OR COALESCE(c.name, '') ILIKE #{keywordPattern} ESCAPE '\\'
                    )
                </if>
            </where>
            </script>
            """)
    long countAdminGrants(
            @Param("status") String status,
            @Param("keywordPattern") String keywordPattern);
}

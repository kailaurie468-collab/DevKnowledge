package com.devknowledge.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.UUID;

/**
 * 首页「确实好玩」每日每人限 1 次点击持久化 Mapper。
 */
@Mapper
public interface LandingFunClickMapper {

    /**
     * 原子写入当日点击记录；同一 actor_key 在同一 click_date 下重复点击由唯一约束静默忽略并返回 0。
     */
    @Insert("""
            INSERT INTO landing_fun_clicks (id, actor_key, click_date)
            VALUES (#{id}::uuid, #{actorKey}, #{clickDate})
            ON CONFLICT (actor_key, click_date) DO NOTHING
            """)
    int insertIgnoreConflict(@Param("id") UUID id,
                             @Param("actorKey") String actorKey,
                             @Param("clickDate") LocalDate clickDate);

    @Select("SELECT COUNT(*) FROM landing_fun_clicks")
    long countTotal();

    @Select("""
            SELECT COUNT(*) FROM landing_fun_clicks
            WHERE actor_key = #{actorKey} AND click_date = #{clickDate}
            """)
    int countByActorAndDate(@Param("actorKey") String actorKey,
                            @Param("clickDate") LocalDate clickDate);
}

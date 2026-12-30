package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.LuckyWheelPrize;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.util.UUID;

/**
 * 幸运大转盘奖项 Mapper（lucky_wheel_prizes）。
 */
@Mapper
public interface LuckyWheelPrizeMapper extends BaseMapper<LuckyWheelPrize> {

    /**
     * 原子校验库存并在限量场景下扣减 1 件库存（total_stock < 0 表示无限库存，保持不变并返回 1）。
     *
     * @param id 奖项 ID
     * @return 更新行数（1 表示成功占用库存，0 表示已禁用或库存不足）
     */
    @Update("""
            UPDATE lucky_wheel_prizes
            SET remaining_stock = CASE
                    WHEN total_stock < 0 THEN remaining_stock
                    ELSE remaining_stock - 1
                END,
                updated_at = NOW()
            WHERE id = #{id}
              AND enabled = TRUE
              AND (total_stock < 0 OR remaining_stock > 0)
            """)
    int decrementStockAtomically(@Param("id") UUID id);
}

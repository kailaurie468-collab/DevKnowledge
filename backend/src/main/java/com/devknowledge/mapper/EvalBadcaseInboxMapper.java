package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.EvalBadcaseInbox;
import org.apache.ibatis.annotations.Mapper;

/**
 * 线上 Bad Case 评测收件箱 Mapper
 */
@Mapper
public interface EvalBadcaseInboxMapper extends BaseMapper<EvalBadcaseInbox> {
}

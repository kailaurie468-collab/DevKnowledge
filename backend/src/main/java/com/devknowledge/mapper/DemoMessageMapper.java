package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.DemoMessage;
import org.apache.ibatis.annotations.Mapper;

/**
 * 多轮对话消息 Mapper
 */
@Mapper
public interface DemoMessageMapper extends BaseMapper<DemoMessage> {
}

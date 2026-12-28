package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.DemoSession;
import org.apache.ibatis.annotations.Mapper;

/**
 * 多轮对话会话 Mapper
 */
@Mapper
public interface DemoSessionMapper extends BaseMapper<DemoSession> {
}

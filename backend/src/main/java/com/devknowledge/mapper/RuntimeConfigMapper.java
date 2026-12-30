package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.RuntimeConfig;
import org.apache.ibatis.annotations.Mapper;

/**
 * 动态运行配置表 Mapper（runtime_configs）。
 */
@Mapper
public interface RuntimeConfigMapper extends BaseMapper<RuntimeConfig> {
}

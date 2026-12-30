package com.devknowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.devknowledge.model.RequestSpan;
import org.apache.ibatis.annotations.InsertProvider;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@Mapper
public interface RequestSpanMapper extends BaseMapper<RequestSpan> {

    /**
     * 单 SQL 批量写入同一请求的全部阶段耗时记录，避免循环逐条 autocommit 写库争抢连接池。
     */
    @InsertProvider(type = SpanSqlProvider.class, method = "insertBatch")
    int insertBatch(@Param("spans") List<RequestSpan> spans);

    class SpanSqlProvider {
        public static String insertBatch(@Param("spans") List<RequestSpan> spans) {
            if (spans == null || spans.isEmpty()) {
                return "SELECT 1 WHERE FALSE";
            }
            String values = IntStream.range(0, spans.size())
                    .mapToObj(i -> String.format(
                            "(#{spans[%d].id}::uuid, #{spans[%d].requestId}, #{spans[%d].stage}, " +
                            "#{spans[%d].status}, COALESCE(#{spans[%d].durationMs}, 0), COALESCE(#{spans[%d].createdAt}, NOW()))",
                            i, i, i, i, i, i))
                    .collect(Collectors.joining(", "));
            return "INSERT INTO request_spans (id, request_id, stage, status, duration_ms, created_at) VALUES " + values;
        }
    }
}

package com.devknowledge.dto;

import com.devknowledge.model.EvalBadcaseInbox;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 管理员评测收件箱分页响应，页码从 1 开始。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class EvalInboxPageResponse {

    private List<EvalBadcaseInbox> items;
    private int page;
    private int size;
    private long total;
    private int totalPages;
    private boolean hasNext;
    private boolean hasPrevious;
}

package com.devknowledge.model;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;

/**
 * 知识库词项文档频率（DF）实体
 * 对应表：kb_term_df，复合主键 (kb_id, term)，供 PG 原生双通道词法检索按低 DF 补强锚定词。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("kb_term_df")
public class KbTermDf {

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID kbId;

    /** 归一化后的检索词项（与 kb_chunks.tsv simple 词元一致） */
    private String term;

    /** 包含该词项的就绪切片数（Document/Chunk Frequency） */
    private Integer df;
}

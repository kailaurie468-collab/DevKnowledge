package com.devknowledge.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Getter;
import lombok.ToString;

import java.util.UUID;

/**
 * 更新多轮对话会话请求体（支持 PATCH 增量更新与显式传 null 清空 kbId / frameworkId / skillId / language）
 */
@Getter
@ToString
public class UpdateDemoSessionRequest {

    private String title;
    private String status;
    private String language;
    private UUID frameworkId;
    private UUID kbId;
    private UUID skillId;
    private Integer topK;
    private String retrievalSource;
    private Boolean cagMode;
    private UUID aiConfigId;
    private String aiModel;

    @JsonIgnore
    private boolean languagePresent;
    @JsonIgnore
    private boolean frameworkIdPresent;
    @JsonIgnore
    private boolean kbIdPresent;
    @JsonIgnore
    private boolean skillIdPresent;
    @JsonIgnore
    private boolean aiConfigIdPresent;
    @JsonIgnore
    private boolean aiModelPresent;

    public void setTitle(String title) {
        this.title = title;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public void setLanguage(String language) {
        this.language = language;
        this.languagePresent = true;
    }

    public void setFrameworkId(UUID frameworkId) {
        this.frameworkId = frameworkId;
        this.frameworkIdPresent = true;
    }

    public void setKbId(UUID kbId) {
        this.kbId = kbId;
        this.kbIdPresent = true;
    }

    public void setSkillId(UUID skillId) {
        this.skillId = skillId;
        this.skillIdPresent = true;
    }

    public void setTopK(Integer topK) {
        this.topK = topK;
    }

    public void setRetrievalSource(String retrievalSource) {
        this.retrievalSource = retrievalSource;
    }

    public void setCagMode(Boolean cagMode) {
        this.cagMode = cagMode;
    }

    public void setAiConfigId(UUID aiConfigId) {
        this.aiConfigId = aiConfigId;
        this.aiConfigIdPresent = true;
    }

    public void setAiModel(String aiModel) {
        this.aiModel = aiModel;
        this.aiModelPresent = true;
    }
}

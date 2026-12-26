package com.wbdata.quality.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("wb_quality_check_log")
public class WbQualityCheckLog {

    public static final String STATUS_PASSED = "PASSED";
    public static final String STATUS_WARNED = "WARNED";
    public static final String STATUS_BLOCKED = "BLOCKED";
    public static final String STATUS_ERROR = "ERROR";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;
    private String executionId;
    private String flowId;
    private String taskId;
    private Long datasourceId;
    private String datasourceName;
    private String targetDatabase;
    private String targetTable;
    private String whereClause;
    private String overallStatus;
    private Integer totalRules;
    private Integer passedRules;
    private Integer warnedRules;
    private Integer blockedRules;
    private Boolean alertSent;
    private String resultsJson;
    private Long durationMs;
    private LocalDateTime createdAt;
}

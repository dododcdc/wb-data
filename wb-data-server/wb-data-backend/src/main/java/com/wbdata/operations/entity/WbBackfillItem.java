package com.wbdata.operations.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("wb_backfill_item")
public class WbBackfillItem {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_SKIPPED = "SKIPPED";
    public static final String STATUS_CANCELLED = "CANCELLED";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long batchId;

    private Long groupId;

    private Integer periodIndex;

    private String scheduleKey;

    private String plannedTime;

    private Integer topoOrder;

    private String flowId;

    private String flowPath;

    private String namespace;

    private String itemKey;

    private String upstreamFlowIdsJson;

    private String upstreamItemKeysJson;

    private String status;

    private String executionId;

    private String errorMessage;

    private LocalDateTime startedAt;

    private LocalDateTime finishedAt;

    private LocalDateTime updatedAt;
}

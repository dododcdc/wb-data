package com.wbdata.operations.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("wb_backfill_batch")
public class WbBackfillBatch {

    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_PAUSED = "PAUSED";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_PARTIAL_FAILED = "PARTIAL_FAILED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_CANCELLED = "CANCELLED";

    public static final String ORDER_ASC = "ASC";
    public static final String ORDER_DESC = "DESC";

    public static final String FAILURE_STOP = "STOP_ON_FAILURE";
    public static final String FAILURE_CONTINUE = "CONTINUE_ON_FAILURE";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;

    private String name;

    private String branch;

    private String namespace;

    private String rootFlowId;

    private String rootFlowPath;

    private String rootFlowIdsJson;

    private Boolean includeDownstream;

    private String selectedFlowIdsJson;

    private String schedulePeriod;

    private String timezone;

    private String startTime;

    private String endTime;

    private String plannedTimesJson;

    private String runOrder;

    private Integer maxConcurrency;

    private String failurePolicy;

    private Boolean bypassExternalGate;

    private String status;

    private Integer totalItems;

    private Integer pendingItems;

    private Integer runningItems;

    private Integer successItems;

    private Integer failedItems;

    private Integer skippedItems;

    private Integer cancelledItems;

    private Long createdBy;

    private String createdByName;

    private LocalDateTime createdAt;

    private LocalDateTime startedAt;

    private LocalDateTime finishedAt;

    private LocalDateTime updatedAt;
}

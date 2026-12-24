package com.wbdata.alert.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("wb_alert_delivery_log")
public class WbAlertDeliveryLog {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;

    private Long ruleId;

    private String ruleNameSnapshot;

    private Long channelId;

    private String channelNameSnapshot;

    private String channelType;

    private String eventType;

    private String dedupKey;

    private String branch;

    private String kestraNamespace;

    private String flowId;

    private String flowPath;

    private String flowName;

    private String executionId;

    private String ownerName;

    private String status;

    private Integer retryCount;

    private Integer httpStatus;

    private String errorMessage;

    private String payloadSummary;

    private LocalDateTime triggeredAt;

    private LocalDateTime sentAt;

    private LocalDateTime createdAt;
}

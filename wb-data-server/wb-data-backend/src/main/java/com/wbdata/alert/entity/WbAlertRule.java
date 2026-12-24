package com.wbdata.alert.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("wb_alert_rule")
public class WbAlertRule {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;

    private String name;

    private Boolean enabled;

    private String scopeType;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String branch;

    private String flowPathsJson;

    private Boolean onFailed;

    private Boolean excludeGateFailed;

    private Boolean onTimeout;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Integer timeoutMinutes;

    private Boolean onRecovery;

    private Boolean onKilled;

    private String channelIdsJson;

    private Boolean mentionOwner;

    private Long createdBy;

    private Long updatedBy;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}

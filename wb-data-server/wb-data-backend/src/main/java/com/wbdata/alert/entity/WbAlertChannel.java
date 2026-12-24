package com.wbdata.alert.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("wb_alert_channel")
public class WbAlertChannel {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;

    private String name;

    private String channelType;

    private String endpointUrlEnc;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String secretEnc;

    private Boolean enabled;

    private Long createdBy;

    private Long updatedBy;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}

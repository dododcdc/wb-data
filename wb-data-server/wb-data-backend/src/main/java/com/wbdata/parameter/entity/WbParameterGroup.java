package com.wbdata.parameter.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("wb_parameter_group")
public class WbParameterGroup {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String scope;
    private Long groupId;
    private Long scopeGroupId;
    private String code;
    private String name;
    private String description;
    private Integer version;
    private Integer revision;
    private String status;
    private String visibility;
    private Long ownerUserId;
    private Long createdBy;
    private Long updatedBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}

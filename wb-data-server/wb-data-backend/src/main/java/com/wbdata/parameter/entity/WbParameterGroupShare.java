package com.wbdata.parameter.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("wb_parameter_group_share")
public class WbParameterGroupShare {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long parameterGroupId;
    private Long targetGroupId;
    private Long createdBy;
    private LocalDateTime createdAt;
}

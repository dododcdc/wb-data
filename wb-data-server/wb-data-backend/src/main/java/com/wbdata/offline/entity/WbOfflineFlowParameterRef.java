package com.wbdata.offline.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("wb_offline_flow_parameter_ref")
public class WbOfflineFlowParameterRef {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long flowIndexId;
    private Long flowGroupId;
    private String flowPath;
    private String branch;
    private String paramScope;
    private Long sourceGroupId;
    private String paramGroupCode;
    private Integer boundVersion;
}

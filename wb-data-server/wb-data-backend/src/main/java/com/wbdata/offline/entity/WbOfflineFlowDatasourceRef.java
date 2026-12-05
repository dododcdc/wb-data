package com.wbdata.offline.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("wb_offline_flow_datasource_ref")
public class WbOfflineFlowDatasourceRef {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long flowIndexId;

    private Long groupId;

    private String branch;

    private Long datasourceId;
}

package com.wbdata.query.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@TableName("wb_datasource_query_daily")
public class WbDatasourceQueryDaily {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;

    private Long datasourceId;

    private LocalDate statDate;

    private Integer queryCount;

    private LocalDateTime updatedAt;
}

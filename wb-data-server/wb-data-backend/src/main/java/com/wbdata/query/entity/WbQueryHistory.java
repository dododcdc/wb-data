package com.wbdata.query.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("wb_query_history")
public class WbQueryHistory {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;

    private Long userId;

    private Long datasourceId;

    private String datasourceName;

    private String datasourceType;

    private String databaseName;

    private String sqlText;

    private String status;

    private Long executionTimeMs;

    private Integer rowCount;

    private String errorMessage;

    private LocalDateTime executedAt;
}

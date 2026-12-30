package com.wbdata.query.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("wb_query_cancel_signal")
public class WbQueryCancelSignal {

    @TableId(type = IdType.INPUT)
    private String queryId;

    private Long requesterUserId;

    private Boolean requesterIsAdmin;

    private LocalDateTime expiresAt;

    private LocalDateTime createdAt;
}

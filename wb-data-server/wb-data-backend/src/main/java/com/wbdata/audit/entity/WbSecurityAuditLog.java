package com.wbdata.audit.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("wb_security_audit_log")
public class WbSecurityAuditLog {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String event;

    private Long actorUserId;

    private String target;

    private String result;

    private String detail;

    private String traceId;

    private LocalDateTime createdAt;
}

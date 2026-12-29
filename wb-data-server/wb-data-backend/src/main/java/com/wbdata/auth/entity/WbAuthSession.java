package com.wbdata.auth.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("wb_auth_session")
public class WbAuthSession {

    @TableId(type = IdType.INPUT)
    private String tokenHash;

    private Long userId;

    private Long authVersion;

    private LocalDateTime expiresAt;

    private LocalDateTime createdAt;
}

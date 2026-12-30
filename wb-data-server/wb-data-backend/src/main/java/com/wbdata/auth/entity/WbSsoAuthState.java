package com.wbdata.auth.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("wb_sso_auth_state")
public class WbSsoAuthState {

    @TableId(type = IdType.INPUT)
    private String state;

    private String providerId;

    private String nonce;

    private String codeVerifier;

    private String browserBindingToken;

    private String returnTo;

    private LocalDateTime expiresAt;

    private LocalDateTime createdAt;
}

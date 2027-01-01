package com.wbdata.auth.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("wb_auth_provider_config")
public class WbAuthProviderConfig {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String providerKey;

    private String protocol;

    private String displayName;

    private Boolean enabled;

    private Integer sortOrder;

    private String clientId;

    private String clientSecretEnc;

    private String redirectUri;

    private String configJson;

    private Boolean autoLinkByUsername;

    private Boolean autoCreateUser;

    private Long createdBy;

    private Long updatedBy;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}

package com.wbdata.auth.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("wb_auth_settings")
public class WbAuthSettings {

    public static final String GLOBAL_KEY = "global";

    @TableId
    private String settingKey;

    private Boolean allowLocalLogin;

    private Long updatedBy;

    private LocalDateTime updatedAt;
}

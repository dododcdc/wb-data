package com.wbdata.user.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("wb_user_identity")
public class WbUserIdentity {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String provider;

    private String externalSubject;

    private String externalUsername;

    private String externalDisplayName;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}

package com.wbdata.git.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("wb_offline_publish_flow")
public class WbOfflinePublishFlow {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long publishRecordId;

    private Long groupId;

    private String branch;

    private String flowPath;

    private String attributedSha;
}

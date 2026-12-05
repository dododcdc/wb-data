package com.wbdata.offline.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("wb_offline_folder_index")
public class WbOfflineFolderIndex {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;

    private String branch;

    private String folderPath;

    private String parentDir;

    private String name;
}

package com.wbdata.git.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wbdata.git.entity.WbOfflinePublishFlow;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

public interface WbOfflinePublishFlowMapper extends BaseMapper<WbOfflinePublishFlow> {

    record PublishedFlowRow(
            Long publishRecordId,
            String beforeSha,
            String afterSha,
            LocalDateTime pushedAt,
            String syncStatus,
            String attributedSha
    ) {
    }

    @Insert("""
            <script>
            INSERT IGNORE INTO wb_offline_publish_flow
                (publish_record_id, group_id, branch, flow_path, attributed_sha)
            VALUES
            <foreach collection="items" item="item" separator=",">
                (#{item.publishRecordId}, #{item.groupId}, #{item.branch}, #{item.flowPath}, #{item.attributedSha})
            </foreach>
            </script>
            """)
    int insertBatchIgnore(@Param("items") List<WbOfflinePublishFlow> items);

    @Select("""
            SELECT r.id AS publishRecordId,
                   r.before_sha AS beforeSha,
                   r.after_sha AS afterSha,
                   r.pushed_at AS pushedAt,
                   r.sync_status AS syncStatus,
                   pf.attributed_sha AS attributedSha
            FROM wb_offline_publish_flow pf
            JOIN wb_offline_publish_record r ON r.id = pf.publish_record_id
            WHERE pf.group_id = #{groupId}
              AND pf.branch = #{branch}
              AND pf.flow_path = #{flowPath}
              AND r.sync_enabled_at_push = TRUE
            ORDER BY r.pushed_at ASC, r.created_at ASC, r.id ASC
            """)
    List<PublishedFlowRow> findPublishedFlows(@Param("groupId") Long groupId,
                                              @Param("branch") String branch,
                                              @Param("flowPath") String flowPath);
}

package com.wbdata.quality.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wbdata.quality.entity.WbQualityCheckLog;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

public interface WbQualityCheckLogMapper extends BaseMapper<WbQualityCheckLog> {

    @Select("""
            SELECT *
            FROM wb_quality_check_log
            WHERE group_id = #{groupId} AND execution_id = #{executionId}
            ORDER BY id ASC
            """)
    List<WbQualityCheckLog> findByGroupAndExecution(@Param("groupId") Long groupId,
                                                    @Param("executionId") String executionId);

    @Select("""
            <script>
            SELECT COUNT(*)
            FROM wb_quality_check_log
            WHERE group_id = #{groupId}
            <if test="status != null and status != ''">
              AND overall_status = #{status}
            </if>
            <if test="keywordLike != null and keywordLike != ''">
              AND (flow_id LIKE #{keywordLike} OR task_id LIKE #{keywordLike} OR target_table LIKE #{keywordLike})
            </if>
            </script>
            """)
    long countFiltered(@Param("groupId") Long groupId,
                       @Param("status") String status,
                       @Param("keywordLike") String keywordLike);

    @Select("""
            <script>
            SELECT *
            FROM wb_quality_check_log
            WHERE group_id = #{groupId}
            <if test="status != null and status != ''">
              AND overall_status = #{status}
            </if>
            <if test="keywordLike != null and keywordLike != ''">
              AND (flow_id LIKE #{keywordLike} OR task_id LIKE #{keywordLike} OR target_table LIKE #{keywordLike})
            </if>
            ORDER BY id DESC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<WbQualityCheckLog> findFilteredPage(@Param("groupId") Long groupId,
                                             @Param("status") String status,
                                             @Param("keywordLike") String keywordLike,
                                             @Param("limit") int limit,
                                             @Param("offset") int offset);
}

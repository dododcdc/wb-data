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

    @Select("""
            SELECT l.*
            FROM wb_quality_check_log l
            INNER JOIN (
                SELECT datasource_id,
                       LOWER(COALESCE(target_database, '')) AS norm_db,
                       LOWER(COALESCE(target_table, '')) AS norm_tbl,
                       MAX(id) AS max_id
                FROM wb_quality_check_log
                WHERE group_id = #{groupId}
                  AND target_table IS NOT NULL
                  AND target_table <> ''
                GROUP BY datasource_id, LOWER(COALESCE(target_database, '')), LOWER(COALESCE(target_table, ''))
            ) latest ON l.id = latest.max_id
            """)
    List<WbQualityCheckLog> findLatestPerTableByGroup(@Param("groupId") Long groupId);

    @Select("""
            SELECT *
            FROM wb_quality_check_log
            WHERE group_id = #{groupId}
              AND datasource_id = #{dataSourceId}
              AND LOWER(COALESCE(target_table, '')) = LOWER(#{targetTable})
              AND (
                    #{targetDatabase} IS NULL
                    OR #{targetDatabase} = ''
                    OR target_database IS NULL
                    OR target_database = ''
                    OR LOWER(target_database) = LOWER(#{targetDatabase})
              )
            ORDER BY id DESC
            LIMIT #{limit}
            """)
    List<WbQualityCheckLog> findRecentByTable(@Param("groupId") Long groupId,
                                              @Param("dataSourceId") Long dataSourceId,
                                              @Param("targetDatabase") String targetDatabase,
                                              @Param("targetTable") String targetTable,
                                              @Param("limit") int limit);
}

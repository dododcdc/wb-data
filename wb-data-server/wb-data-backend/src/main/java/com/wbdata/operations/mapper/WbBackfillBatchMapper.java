package com.wbdata.operations.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wbdata.operations.dto.BackfillCreatorSummary;
import com.wbdata.operations.entity.WbBackfillBatch;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

public interface WbBackfillBatchMapper extends BaseMapper<WbBackfillBatch> {

    @Select("""
            SELECT *
            FROM wb_backfill_batch
            WHERE status = #{status}
            ORDER BY id ASC
            """)
    List<WbBackfillBatch> findByStatus(@Param("status") String status);

    @Select("""
            SELECT *
            FROM wb_backfill_batch
            WHERE id = #{id} AND group_id = #{groupId}
            LIMIT 1
            """)
    WbBackfillBatch findByIdAndGroup(@Param("id") Long id, @Param("groupId") Long groupId);

    @Select("""
            SELECT created_by AS userId,
                   COALESCE(NULLIF(MAX(created_by_name), ''), CONCAT('#', created_by)) AS displayName,
                   COUNT(*) AS count
            FROM wb_backfill_batch
            WHERE group_id = #{groupId} AND created_by IS NOT NULL
            GROUP BY created_by
            ORDER BY count DESC, created_by ASC
            """)
    List<BackfillCreatorSummary> listCreators(@Param("groupId") Long groupId);

    @Select("""
            <script>
            SELECT COUNT(*)
            FROM wb_backfill_batch
            WHERE group_id = #{groupId}
            <if test="status != null and status != ''">
              AND status = #{status}
            </if>
            <if test="branch != null and branch != ''">
              AND branch = #{branch}
            </if>
            <if test="keywordLike != null and keywordLike != ''">
              AND (name LIKE #{keywordLike} OR root_flow_id LIKE #{keywordLike} OR root_flow_path LIKE #{keywordLike})
            </if>
            <if test="createdBy != null">
              AND created_by = #{createdBy}
            </if>
            <if test="createdFrom != null">
              AND created_at &gt;= #{createdFrom}
            </if>
            <if test="createdTo != null">
              AND created_at &lt;= #{createdTo}
            </if>
            </script>
            """)
    long countFiltered(@Param("groupId") Long groupId,
                       @Param("status") String status,
                       @Param("branch") String branch,
                       @Param("keywordLike") String keywordLike,
                       @Param("createdBy") Long createdBy,
                       @Param("createdFrom") LocalDateTime createdFrom,
                       @Param("createdTo") LocalDateTime createdTo);

    @Select("""
            <script>
            SELECT *
            FROM wb_backfill_batch
            WHERE group_id = #{groupId}
            <if test="status != null and status != ''">
              AND status = #{status}
            </if>
            <if test="branch != null and branch != ''">
              AND branch = #{branch}
            </if>
            <if test="keywordLike != null and keywordLike != ''">
              AND (name LIKE #{keywordLike} OR root_flow_id LIKE #{keywordLike} OR root_flow_path LIKE #{keywordLike})
            </if>
            <if test="createdBy != null">
              AND created_by = #{createdBy}
            </if>
            <if test="createdFrom != null">
              AND created_at &gt;= #{createdFrom}
            </if>
            <if test="createdTo != null">
              AND created_at &lt;= #{createdTo}
            </if>
            ORDER BY id DESC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<WbBackfillBatch> findFilteredPage(@Param("groupId") Long groupId,
                                           @Param("status") String status,
                                           @Param("branch") String branch,
                                           @Param("keywordLike") String keywordLike,
                                           @Param("createdBy") Long createdBy,
                                           @Param("createdFrom") LocalDateTime createdFrom,
                                           @Param("createdTo") LocalDateTime createdTo,
                                           @Param("limit") int limit,
                                           @Param("offset") int offset);
}

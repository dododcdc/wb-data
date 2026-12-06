package com.wbdata.offline.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wbdata.offline.entity.WbOfflineFlowParameterRef;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface WbOfflineFlowParameterRefMapper extends BaseMapper<WbOfflineFlowParameterRef> {

    @Delete("DELETE FROM wb_offline_flow_parameter_ref WHERE flow_index_id = #{flowIndexId}")
    int deleteByFlowIndexId(@Param("flowIndexId") Long flowIndexId);

    @Delete("""
            <script>
            DELETE FROM wb_offline_flow_parameter_ref
            WHERE flow_index_id IN
            <foreach collection="flowIndexIds" item="fid" open="(" separator="," close=")">
                #{fid}
            </foreach>
            </script>
            """)
    int deleteByFlowIndexIds(@Param("flowIndexIds") List<Long> flowIndexIds);

    @Insert("""
            <script>
            INSERT INTO wb_offline_flow_parameter_ref
                (flow_index_id, flow_group_id, flow_path, branch, param_scope, source_group_id, param_group_code, bound_version)
            VALUES
            <foreach collection="items" item="item" separator=",">
                (#{item.flowIndexId}, #{item.flowGroupId}, #{item.flowPath}, #{item.branch},
                 #{item.paramScope}, #{item.sourceGroupId}, #{item.paramGroupCode}, #{item.boundVersion})
            </foreach>
            </script>
            """)
    int insertBatch(@Param("items") List<WbOfflineFlowParameterRef> items);

    @Update("""
            UPDATE wb_offline_flow_parameter_ref
            SET flow_path = #{flowPath}, branch = #{branch}
            WHERE flow_index_id = #{flowIndexId}
            """)
    int updateFlowPathAndBranch(@Param("flowIndexId") Long flowIndexId,
                                @Param("flowPath") String flowPath,
                                @Param("branch") String branch);

    @Update("""
            UPDATE wb_offline_flow_parameter_ref
            SET flow_path = CONCAT(#{newPrefix}, SUBSTRING(flow_path, CHAR_LENGTH(#{oldPrefix}) + 1))
            WHERE flow_group_id = #{groupId} AND branch = #{branch}
              AND flow_path LIKE #{oldPrefixLike} ESCAPE '\\\\'
            """)
    int batchMoveFolderFlowPaths(@Param("groupId") Long groupId,
                                 @Param("branch") String branch,
                                 @Param("oldPrefix") String oldPrefix,
                                 @Param("oldPrefixLike") String oldPrefixLike,
                                 @Param("newPrefix") String newPrefix);

    @Select("""
            <script>
            SELECT id, flow_index_id, flow_group_id, flow_path, branch,
                   param_scope, source_group_id, param_group_code, bound_version
            FROM wb_offline_flow_parameter_ref
            WHERE param_scope = #{paramScope}
              AND param_group_code = #{paramGroupCode}
              <choose>
                <when test="sourceGroupId != null">
                  AND source_group_id = #{sourceGroupId}
                </when>
                <otherwise>
                  AND source_group_id IS NULL
                </otherwise>
              </choose>
            ORDER BY flow_group_id ASC, flow_path ASC, branch ASC
            </script>
            """)
    List<WbOfflineFlowParameterRef> findByTarget(@Param("paramScope") String paramScope,
                                                 @Param("sourceGroupId") Long sourceGroupId,
                                                 @Param("paramGroupCode") String paramGroupCode);
}

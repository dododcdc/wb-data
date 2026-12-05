package com.wbdata.offline.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wbdata.offline.entity.WbOfflineFlowDatasourceRef;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

public interface WbOfflineFlowDatasourceRefMapper extends BaseMapper<WbOfflineFlowDatasourceRef> {

    record DatasourceRefCount(Long datasourceId, Long flowCount) {
    }

    @Delete("DELETE FROM wb_offline_flow_datasource_ref WHERE flow_index_id = #{flowIndexId}")
    int deleteByFlowIndexId(@Param("flowIndexId") Long flowIndexId);

    @Delete("""
            <script>
            DELETE FROM wb_offline_flow_datasource_ref
            WHERE flow_index_id IN
            <foreach collection="flowIndexIds" item="fid" open="(" separator="," close=")">
                #{fid}
            </foreach>
            </script>
            """)
    int deleteByFlowIndexIds(@Param("flowIndexIds") List<Long> flowIndexIds);

    @Insert("""
            <script>
            INSERT IGNORE INTO wb_offline_flow_datasource_ref
                (flow_index_id, group_id, branch, datasource_id)
            VALUES
            <foreach collection="items" item="item" separator=",">
                (#{item.flowIndexId}, #{item.groupId}, #{item.branch}, #{item.datasourceId})
            </foreach>
            </script>
            """)
    int insertBatchIgnore(@Param("items") List<WbOfflineFlowDatasourceRef> items);

    @Select("""
            SELECT datasource_id AS datasourceId, COUNT(DISTINCT flow_index_id) AS flowCount
            FROM wb_offline_flow_datasource_ref
            WHERE group_id = #{groupId} AND branch = #{branch}
            GROUP BY datasource_id
            """)
    List<DatasourceRefCount> countByGroupAndBranchGroupByDatasource(@Param("groupId") Long groupId,
                                                                    @Param("branch") String branch);
}

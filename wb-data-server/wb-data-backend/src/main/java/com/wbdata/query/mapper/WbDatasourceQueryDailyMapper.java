package com.wbdata.query.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wbdata.query.entity.WbDatasourceQueryDaily;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

public interface WbDatasourceQueryDailyMapper extends BaseMapper<WbDatasourceQueryDaily> {

    @Insert("INSERT INTO wb_datasource_query_daily (group_id, datasource_id, stat_date, query_count) " +
            "VALUES (#{groupId}, #{datasourceId}, #{statDate}, 1) " +
            "ON DUPLICATE KEY UPDATE query_count = query_count + 1")
    void incrementDailyCount(@Param("groupId") Long groupId,
                             @Param("datasourceId") Long datasourceId,
                             @Param("statDate") LocalDate statDate);

    @Select("SELECT datasource_id AS dataSourceId, SUM(query_count) AS totalCount " +
            "FROM wb_datasource_query_daily " +
            "WHERE group_id = #{groupId} AND stat_date >= #{fromDate} AND stat_date <= #{toDate} " +
            "GROUP BY datasource_id")
    List<DataSourceQueryCountRow> sumByGroupAndDateRange(@Param("groupId") Long groupId,
                                                         @Param("fromDate") LocalDate fromDate,
                                                         @Param("toDate") LocalDate toDate);

    record DataSourceQueryCountRow(Long dataSourceId, long totalCount) {
    }
}

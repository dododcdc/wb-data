package com.wbdata.query.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wbdata.query.entity.WbQueryHistory;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;

public interface WbQueryHistoryMapper extends BaseMapper<WbQueryHistory> {

    @Delete("DELETE FROM wb_query_history WHERE executed_at < #{cutoff} LIMIT #{limit}")
    int deleteExecutedBeforeBatch(@Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);
}

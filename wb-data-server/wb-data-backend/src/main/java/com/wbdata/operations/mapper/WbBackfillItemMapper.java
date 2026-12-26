package com.wbdata.operations.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wbdata.operations.entity.WbBackfillItem;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

public interface WbBackfillItemMapper extends BaseMapper<WbBackfillItem> {

    @Select("""
            SELECT *
            FROM wb_backfill_item
            WHERE batch_id = #{batchId}
            ORDER BY period_index ASC, topo_order ASC, id ASC
            """)
    List<WbBackfillItem> findByBatchIdOrdered(@Param("batchId") Long batchId);
}

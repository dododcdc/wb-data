package com.wbdata.alert.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wbdata.alert.entity.WbAlertDeliveryLog;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;

@Mapper
public interface WbAlertDeliveryLogMapper extends BaseMapper<WbAlertDeliveryLog> {

    @Select("""
            SELECT *
            FROM wb_alert_delivery_log
            WHERE group_id = #{groupId}
              AND rule_id = #{ruleId}
              AND branch = #{branch}
              AND flow_id = #{flowId}
              AND event_type IN ('FAILED', 'GATE_FAILED', 'TIMEOUT', 'RECOVERY')
            ORDER BY triggered_at DESC, id DESC
            LIMIT 1
            """)
    WbAlertDeliveryLog findLatestStateEventForRuleFlow(@Param("groupId") Long groupId,
                                                       @Param("ruleId") Long ruleId,
                                                       @Param("branch") String branch,
                                                       @Param("flowId") String flowId);

    @Delete("DELETE FROM wb_alert_delivery_log WHERE triggered_at < #{cutoff}")
    int deleteOlderThan(@Param("cutoff") LocalDateTime cutoff);
}

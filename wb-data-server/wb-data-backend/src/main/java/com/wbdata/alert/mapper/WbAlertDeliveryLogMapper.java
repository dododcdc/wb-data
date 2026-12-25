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
              AND event_type IN ('FAILED', 'GATE_FAILED', 'TIMEOUT', 'SLA_BREACH', 'RECOVERY')
            ORDER BY triggered_at DESC, id DESC
            LIMIT 1
            """)
    WbAlertDeliveryLog findLatestStateEventForRuleFlow(@Param("groupId") Long groupId,
                                                       @Param("ruleId") Long ruleId,
                                                       @Param("branch") String branch,
                                                       @Param("flowId") String flowId);

    @Select("""
            SELECT COUNT(*)
            FROM wb_alert_delivery_log
            WHERE group_id = #{groupId}
              AND rule_id = #{ruleId}
              AND channel_id = #{channelId}
              AND event_type = #{eventType}
              AND branch <=> #{branch}
              AND flow_id <=> #{flowId}
              AND triggered_at >= #{since}
              AND status IN ('PENDING', 'SUCCESS')
            """)
    long countRecentDeliveriesForCooldown(@Param("groupId") Long groupId,
                                          @Param("ruleId") Long ruleId,
                                          @Param("channelId") Long channelId,
                                          @Param("eventType") String eventType,
                                          @Param("branch") String branch,
                                          @Param("flowId") String flowId,
                                          @Param("since") LocalDateTime since);

    @Delete("DELETE FROM wb_alert_delivery_log WHERE triggered_at < #{cutoff}")
    int deleteOlderThan(@Param("cutoff") LocalDateTime cutoff);
}

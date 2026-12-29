package com.wbdata.audit.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wbdata.audit.entity.WbSecurityAuditLog;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;

public interface WbSecurityAuditLogMapper extends BaseMapper<WbSecurityAuditLog> {

    @Delete("DELETE FROM wb_security_audit_log WHERE created_at < #{cutoff} LIMIT #{limit}")
    int deleteCreatedBeforeBatch(@Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);
}

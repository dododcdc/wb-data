package com.wbdata.auth.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wbdata.auth.entity.WbAuthSession;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;

public interface WbAuthSessionMapper extends BaseMapper<WbAuthSession> {

    @Delete("DELETE FROM wb_auth_session WHERE expires_at <= #{cutoffUtc}")
    int deleteExpired(@Param("cutoffUtc") LocalDateTime cutoffUtc);

    @Delete("DELETE FROM wb_auth_session WHERE user_id = #{userId}")
    int deleteByUserId(@Param("userId") Long userId);
}

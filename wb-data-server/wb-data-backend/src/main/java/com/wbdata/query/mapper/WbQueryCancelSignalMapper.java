package com.wbdata.query.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wbdata.query.entity.WbQueryCancelSignal;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;

public interface WbQueryCancelSignalMapper extends BaseMapper<WbQueryCancelSignal> {

    @Insert("INSERT INTO wb_query_cancel_signal (query_id, requester_user_id, requester_is_admin, expires_at, created_at) "
            + "VALUES (#{queryId}, #{requesterUserId}, #{requesterIsAdmin}, #{expiresAt}, #{createdAt}) "
            + "ON DUPLICATE KEY UPDATE requester_is_admin = VALUES(requester_is_admin), expires_at = VALUES(expires_at)")
    int upsertSignal(WbQueryCancelSignal signal);

    @Delete("DELETE FROM wb_query_cancel_signal WHERE query_id = #{queryId}")
    int deleteByQueryId(@Param("queryId") String queryId);

    @Delete("DELETE FROM wb_query_cancel_signal WHERE query_id = #{queryId} AND requester_user_id = #{requesterUserId}")
    int deleteByQueryIdAndRequester(@Param("queryId") String queryId, @Param("requesterUserId") Long requesterUserId);

    @Delete("DELETE FROM wb_query_cancel_signal WHERE expires_at <= #{cutoff}")
    int deleteExpired(@Param("cutoff") LocalDateTime cutoff);
}

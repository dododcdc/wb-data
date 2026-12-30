package com.wbdata.auth.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wbdata.auth.entity.WbSsoAuthState;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;

public interface WbSsoAuthStateMapper extends BaseMapper<WbSsoAuthState> {

    @Select("SELECT state, provider_id, nonce, code_verifier, browser_binding_token, return_to, expires_at, created_at "
            + "FROM wb_sso_auth_state WHERE state = #{state} FOR UPDATE")
    WbSsoAuthState selectForUpdate(@Param("state") String state);

    @Delete("DELETE FROM wb_sso_auth_state WHERE expires_at <= #{cutoff}")
    int deleteExpired(@Param("cutoff") LocalDateTime cutoff);
}

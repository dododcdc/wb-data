package com.wbdata.auth.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wbdata.auth.entity.WbAuthSettings;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface WbAuthSettingsMapper extends BaseMapper<WbAuthSettings> {

    @Select("SELECT setting_key, allow_local_login, updated_by, updated_at FROM wb_auth_settings WHERE setting_key = #{key} FOR UPDATE")
    WbAuthSettings selectForUpdate(@Param("key") String key);
}

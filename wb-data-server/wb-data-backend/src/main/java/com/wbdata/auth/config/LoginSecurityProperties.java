package com.wbdata.auth.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "wbdata.security.login")
public class LoginSecurityProperties {

    /**
     * 同一用户名连续失败次数上限，超过后临时锁定。
     */
    private int maxFailuresPerUsername = 5;

    /**
     * 用户名锁定时长（分钟）。
     */
    private int usernameLockMinutes = 15;

    /**
     * 同一客户端 IP 窗口期内失败次数上限。
     */
    private int maxFailuresPerIp = 20;

    /**
     * IP 失败统计与锁定时长（分钟）。
     */
    private int ipWindowMinutes = 5;

    /**
     * 仅在部署于受信任反向代理（如内置 Nginx / Cloudflare Tunnel）之后时设为 true，
     * 按 CF-Connecting-IP -> X-Real-IP -> X-Forwarded-For 最右有效项的顺序解析真实客户端 IP。
     */
    private boolean trustProxyHeaders = false;
}

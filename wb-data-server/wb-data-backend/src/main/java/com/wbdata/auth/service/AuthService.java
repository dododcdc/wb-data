package com.wbdata.auth.service;

import com.wbdata.auth.config.LoginSecurityProperties;
import com.wbdata.auth.dto.LoginRequest;
import com.wbdata.auth.dto.LoginResponse;
import com.wbdata.common.observability.SecurityAuditLogger;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;

@Slf4j
@Service
public class AuthService {

    /**
     * 固定无效 BCrypt 哈希，仅在用户名不存在时执行一次空比对以削弱时序枚举差异。
     */
    private static final String DUMMY_PASSWORD_HASH =
            "$2a$10$7EqJtq98hPqEX7fNZaFWoOhi5E0S4.kL5eF9w7i7aE9aS2j1Q6kK.";

    private final AuthUserAccountPort userAccountPort;
    private final PasswordEncoder passwordEncoder;
    private final AuthTokenService authTokenService;
    private final LoginRateLimiter loginRateLimiter;

    @Autowired
    public AuthService(AuthUserAccountPort userAccountPort,
                       PasswordEncoder passwordEncoder,
                       AuthTokenService authTokenService,
                       LoginRateLimiter loginRateLimiter) {
        this.userAccountPort = userAccountPort;
        this.passwordEncoder = passwordEncoder;
        this.authTokenService = authTokenService;
        this.loginRateLimiter = loginRateLimiter;
    }

    AuthService(AuthUserAccountPort userAccountPort,
                PasswordEncoder passwordEncoder,
                AuthTokenService authTokenService) {
        this(userAccountPort, passwordEncoder, authTokenService, new LoginRateLimiter(new LoginSecurityProperties()));
    }

    public String resolveClientIp(HttpServletRequest request) {
        return loginRateLimiter.resolveClientIp(request);
    }

    public LoginResponse login(LoginRequest request) {
        return login(request, "unknown");
    }

    public LoginResponse login(LoginRequest request, String clientIp) {
        String username = request.username() == null ? "" : request.username().trim();
        String safeIp = (clientIp == null || clientIp.isBlank()) ? "unknown" : clientIp.trim();

        loginRateLimiter.checkAllowed(username, safeIp);

        AuthUserAccountPort.AuthUserAccount user = userAccountPort.findByUsername(username).orElse(null);
        boolean passwordMatches;
        if (user != null) {
            passwordMatches = passwordEncoder.matches(request.password(), user.passwordHash());
        } else {
            passwordEncoder.matches(request.password(), DUMMY_PASSWORD_HASH);
            passwordMatches = false;
        }

        if (user == null || !passwordMatches) {
            loginRateLimiter.recordFailure(username, safeIp);
            SecurityAuditLogger.record("LOGIN_FAILED", null, username, "FAILED", "ip=" + safeIp);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户名或密码错误");
        }

        if (!"ACTIVE".equalsIgnoreCase(user.status())) {
            SecurityAuditLogger.record("LOGIN_BLOCKED_DISABLED", user.id(), username, "DENIED", "ip=" + safeIp);
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "账号已被禁用");
        }

        loginRateLimiter.recordSuccess(username);
        userAccountPort.updateLastLoginAt(user.id(), LocalDateTime.now());
        LoginResponse loginResponse = authTokenService.issueToken(user);
        log.info("用户 {} 登录成功", user.id());
        SecurityAuditLogger.record("LOGIN_SUCCESS", user.id(), username, "SUCCESS", "ip=" + safeIp);
        return loginResponse;
    }
}

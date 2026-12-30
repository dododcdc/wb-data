package com.wbdata.auth.service;

import com.wbdata.auth.config.LoginSecurityProperties;
import com.wbdata.auth.dto.ChangePasswordRequest;
import com.wbdata.auth.dto.LoginRequest;
import com.wbdata.auth.dto.LoginResponse;
import com.wbdata.auth.sso.SsoAuthService;
import com.wbdata.common.observability.SecurityAuditLogger;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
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
    @Nullable
    private final SsoAuthService ssoAuthService;

    @Autowired
    public AuthService(AuthUserAccountPort userAccountPort,
                       PasswordEncoder passwordEncoder,
                       AuthTokenService authTokenService,
                       LoginRateLimiter loginRateLimiter,
                       @Nullable SsoAuthService ssoAuthService) {
        this.userAccountPort = userAccountPort;
        this.passwordEncoder = passwordEncoder;
        this.authTokenService = authTokenService;
        this.loginRateLimiter = loginRateLimiter;
        this.ssoAuthService = ssoAuthService;
    }

    public AuthService(AuthUserAccountPort userAccountPort,
                       PasswordEncoder passwordEncoder,
                       AuthTokenService authTokenService,
                       LoginRateLimiter loginRateLimiter) {
        this(userAccountPort, passwordEncoder, authTokenService, loginRateLimiter, null);
    }

    AuthService(AuthUserAccountPort userAccountPort,
                PasswordEncoder passwordEncoder,
                AuthTokenService authTokenService) {
        this(userAccountPort, passwordEncoder, authTokenService, new LoginRateLimiter(new LoginSecurityProperties()), null);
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

        if (ssoAuthService != null && !ssoAuthService.isLocalLoginEffective()) {
            SecurityAuditLogger.record("LOGIN_FAILED", null, username, "DENIED",
                    "reason=local_login_disabled ip=" + safeIp);
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前环境已关闭本地账号密码登录，请使用企业单点登录");
        }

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

    public LoginResponse changePassword(AuthSession session, ChangePasswordRequest request, String clientIp) {
        if (session == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "登录状态已失效，请重新登录");
        }
        String safeIp = (clientIp == null || clientIp.isBlank()) ? "unknown" : clientIp.trim();
        String username = session.username() == null ? "" : session.username().trim();
        loginRateLimiter.checkChangePasswordAllowed(session.id(), username, safeIp);

        AuthUserAccountPort.PasswordChangeResult result = userAccountPort.changePasswordIfVerified(
                session.id(),
                storedHash -> passwordEncoder.matches(request.currentPassword(), storedHash),
                storedHash -> passwordEncoder.matches(request.newPassword(), storedHash),
                () -> passwordEncoder.encode(request.newPassword())
        );

        switch (result.status()) {
            case ACCOUNT_UNAVAILABLE -> {
                SecurityAuditLogger.record("USER_CHANGE_PASSWORD", session.id(), username, "DENIED",
                        "reason=account_unavailable ip=" + safeIp);
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前账号不可用");
            }
            case WRONG_CURRENT_PASSWORD -> {
                loginRateLimiter.recordFailure(username, safeIp);
                SecurityAuditLogger.record("USER_CHANGE_PASSWORD", session.id(), username, "FAILED",
                        "reason=wrong_current_password ip=" + safeIp);
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前密码不正确");
            }
            case SAME_AS_CURRENT -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "新密码不能与当前密码相同");
            case UPDATED -> {
                AuthUserAccountPort.AuthUserAccount updated = result.updatedAccount();
                authTokenService.invalidateUserSessions(updated.id());
                loginRateLimiter.recordSuccess(updated.username());
                LoginResponse loginResponse = authTokenService.issueToken(updated);
                log.info("用户 {} 已自助修改密码并轮换会话", updated.id());
                SecurityAuditLogger.record("USER_CHANGE_PASSWORD", updated.id(), updated.username(), "SUCCESS", "ip=" + safeIp);
                return loginResponse;
            }
        }
        throw new IllegalStateException("未处理的改密结果状态: " + result.status());
    }
}

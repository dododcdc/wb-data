package com.wbdata.auth.controller;

import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.dto.AuthContextResponse;
import com.wbdata.auth.dto.ChangePasswordRequest;
import com.wbdata.auth.dto.CurrentUserResponse;
import com.wbdata.auth.dto.LoginRequest;
import com.wbdata.auth.dto.LoginResponse;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.auth.service.AuthContextService;
import com.wbdata.auth.service.AuthService;
import com.wbdata.auth.service.AuthTokenService;
import com.wbdata.common.Result;
import com.wbdata.common.observability.SecurityAuditLogger;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "认证", description = "登录与当前用户信息")
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final AuthContextService authContextService;
    private final AuthTokenService authTokenService;

    @Operation(summary = "登录")
    @PostMapping("/login")
    public Result<LoginResponse> login(@Valid @RequestBody LoginRequest request, HttpServletRequest httpRequest) {
        return Result.success(authService.login(request, authService.resolveClientIp(httpRequest)));
    }

    @Operation(summary = "获取当前登录用户")
    @GetMapping("/me")
    public Result<CurrentUserResponse> me() {
        return Result.success(AuthContext.require().toCurrentUserResponse());
    }

    @Operation(summary = "获取当前用户项目组上下文")
    @GetMapping("/context")
    public Result<AuthContextResponse> context(@RequestParam(required = false) Long groupId) {
        AuthSession session = AuthContext.require();
        return Result.success(authContextService.getContext(session, groupId));
    }

    @Operation(summary = "切换当前项目组")
    @PostMapping("/context")
    public Result<AuthContextResponse> selectGroup(@RequestParam Long groupId) {
        return Result.success(authContextService.selectGroup(AuthContext.require(), groupId));
    }

    @Operation(summary = "登出")
    @PostMapping("/logout")
    public Result<Void> logout(HttpServletRequest request) {
        AuthSession session = AuthContext.current();
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header != null && header.startsWith("Bearer ")) {
            authTokenService.invalidateToken(header.substring(7).trim());
        }
        if (session != null) {
            SecurityAuditLogger.record("LOGOUT", session.id(), session.username(), "SUCCESS", "-");
        }
        return Result.success(null);
    }

    @Operation(summary = "自助修改密码")
    @PostMapping("/change-password")
    public Result<LoginResponse> changePassword(@Valid @RequestBody ChangePasswordRequest request,
                                                HttpServletRequest httpRequest) {
        AuthSession session = AuthContext.require();
        return Result.success(authService.changePassword(session, request, authService.resolveClientIp(httpRequest)));
    }
}

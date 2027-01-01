package com.wbdata.auth.controller;

import com.wbdata.auth.context.AuthContext;
import com.wbdata.auth.dto.AuthProviderConfigRequest;
import com.wbdata.auth.dto.AuthProviderConfigResponse;
import com.wbdata.auth.dto.AuthSettingsRequest;
import com.wbdata.auth.dto.SystemAuthProvidersResponse;
import com.wbdata.auth.service.AuthSession;
import com.wbdata.auth.sso.AuthProviderConfigService;
import com.wbdata.common.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "系统登录认证管理", description = "系统管理员动态配置飞书、钉钉、企业微信与标准 OIDC 登录方式")
@RestController
@RequestMapping("/api/v1/system/auth-providers")
@RequiredArgsConstructor
public class SystemAuthProviderController {

    private final AuthProviderConfigService authProviderConfigService;

    @Operation(summary = "查询全局登录策略与全部外部认证源配置")
    @GetMapping
    public Result<SystemAuthProvidersResponse> overview() {
        AuthContext.requireSystemAdmin();
        return Result.success(authProviderConfigService.getAdminOverview());
    }

    @Operation(summary = "新增外部登录认证源配置")
    @PostMapping
    public Result<AuthProviderConfigResponse> create(@Valid @RequestBody AuthProviderConfigRequest request) {
        AuthSession operator = AuthContext.requireSystemAdmin();
        return Result.success(authProviderConfigService.createProvider(request, operator.id()));
    }

    @Operation(summary = "更新外部登录认证源配置")
    @PutMapping("/{id}")
    public Result<AuthProviderConfigResponse> update(
            @PathVariable Long id,
            @Valid @RequestBody AuthProviderConfigRequest request) {
        AuthSession operator = AuthContext.requireSystemAdmin();
        return Result.success(authProviderConfigService.updateProvider(id, request, operator.id()));
    }

    @Operation(summary = "删除外部登录认证源配置")
    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        AuthSession operator = AuthContext.requireSystemAdmin();
        authProviderConfigService.deleteProvider(id, operator.id());
        return Result.success(null);
    }

    @Operation(summary = "更新全局登录策略（是否允许本地账号密码登录）")
    @PutMapping("/settings")
    public Result<SystemAuthProvidersResponse> updateSettings(@Valid @RequestBody AuthSettingsRequest request) {
        AuthSession operator = AuthContext.requireSystemAdmin();
        return Result.success(authProviderConfigService.updateSettings(
                Boolean.TRUE.equals(request.allowLocalLogin()), operator.id()));
    }
}

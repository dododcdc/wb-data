package com.wbdata.git.controller;

import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.enums.Permission;
import com.wbdata.common.Result;
import com.wbdata.common.observability.SecurityAuditLogger;
import com.wbdata.git.dto.GitConfigResponse;
import com.wbdata.git.dto.SaveGitConfigRequest;
import com.wbdata.git.entity.WbGitConfig;
import com.wbdata.git.service.GitConfigService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping({"/api/v1/git/config", "/api/v1/groups/{groupId}/git/config"})
@RequiredArgsConstructor
public class GitConfigController {

    private final GitConfigService gitConfigService;

    @GetMapping
    public Result<GitConfigResponse> getConfig(@RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context) {
        WbGitConfig config = gitConfigService.getConfig(context.groupId());
        if (config == null) {
            return Result.success(null);
        }
        return Result.success(new GitConfigResponse(
                config.getId(),
                config.getProvider(),
                config.getUsername(),
                config.getToken(),
                config.getBaseUrl()
        ));
    }

    @Operation(summary = "保存 Git 配置")
    @PostMapping
    public Result<Void> saveConfig(@RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
                                   @Valid @RequestBody SaveGitConfigRequest request) {
        gitConfigService.saveConfig(
                context.groupId(),
                request.provider(),
                request.username(),
                request.token(),
                request.baseUrl(),
                context.user().id()
        );
        SecurityAuditLogger.record(
                "GIT_CONFIG_SAVE",
                context.user().id(),
                "group:" + context.groupId(),
                "SUCCESS",
                "provider=" + request.provider()
                        + " username=" + request.username()
                        + " baseUrl=" + sanitizeUrlForAudit(request.baseUrl())
        );
        return Result.success(null);
    }

    private static String sanitizeUrlForAudit(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "-";
        }
        String trimmed = rawUrl.trim();
        try {
            java.net.URI uri = java.net.URI.create(trimmed);
            if (uri.getRawUserInfo() != null) {
                return new java.net.URI(
                        uri.getScheme(),
                        null,
                        uri.getHost(),
                        uri.getPort(),
                        uri.getRawPath(),
                        null,
                        null
                ).toString();
            }
            return trimmed;
        } catch (Exception ex) {
            // 避免将无法解析或内嵌凭据的 URL 原样写入审计日志
            int atIdx = trimmed.indexOf('@');
            int schemeIdx = trimmed.indexOf("://");
            if (atIdx > schemeIdx && schemeIdx >= 0) {
                return trimmed.substring(0, schemeIdx + 3) + "***@" + trimmed.substring(atIdx + 1);
            }
            return trimmed;
        }
    }

    @DeleteMapping
    public Result<Void> deleteConfig(@RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context) {
        gitConfigService.deleteConfig(context.groupId());
        SecurityAuditLogger.record(
                "GIT_CONFIG_DELETE",
                context.user() != null ? context.user().id() : null,
                "group:" + context.groupId(),
                "SUCCESS",
                "-"
        );
        return Result.success(null);
    }

    @PostMapping("/test")
    public Result<String> testConnection(@RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
                                         @Valid @RequestBody SaveGitConfigRequest request) {
        String result = gitConfigService.testConnection(
                request.provider(),
                request.username(),
                request.token(),
                request.baseUrl()
        );
        return Result.success(result);
    }

}

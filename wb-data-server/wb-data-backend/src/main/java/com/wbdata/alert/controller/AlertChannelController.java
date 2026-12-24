package com.wbdata.alert.controller;

import com.wbdata.alert.dto.AlertChannelRequest;
import com.wbdata.alert.dto.AlertChannelResponse;
import com.wbdata.alert.dto.AlertChannelTestResponse;
import com.wbdata.alert.service.AlertChannelService;
import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.enums.Permission;
import com.wbdata.common.Result;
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

import java.util.List;

@RestController
@RequestMapping({"/api/v1/alerts/channels", "/api/v1/groups/{groupId}/alerts/channels"})
@RequiredArgsConstructor
public class AlertChannelController {

    private final AlertChannelService channelService;

    @GetMapping
    public Result<List<AlertChannelResponse>> listChannels(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context) {
        return Result.success(channelService.listChannels(context.groupId()));
    }

    @PostMapping
    public Result<AlertChannelResponse> createChannel(
            @RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
            @Valid @RequestBody AlertChannelRequest request) {
        return Result.success(channelService.createChannel(context.groupId(), context.user().id(), request));
    }

    @PutMapping("/{channelId}")
    public Result<AlertChannelResponse> updateChannel(
            @RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
            @PathVariable Long channelId,
            @Valid @RequestBody AlertChannelRequest request) {
        return Result.success(channelService.updateChannel(context.groupId(), context.user().id(), channelId, request));
    }

    @DeleteMapping("/{channelId}")
    public Result<Void> deleteChannel(
            @RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
            @PathVariable Long channelId) {
        channelService.deleteChannel(context.groupId(), context.user().id(), channelId);
        return Result.success(null);
    }

    @PostMapping("/{channelId}/test")
    public Result<AlertChannelTestResponse> testChannel(
            @RequireGroupAuth(Permission.GROUP_SETTINGS) GroupAuthContext context,
            @PathVariable Long channelId) {
        return Result.success(channelService.testChannel(
                context.groupId(),
                context.user().id(),
                context.groupName(),
                channelId
        ));
    }
}

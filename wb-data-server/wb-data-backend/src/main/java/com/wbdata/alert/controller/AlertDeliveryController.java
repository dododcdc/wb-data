package com.wbdata.alert.controller;

import com.wbdata.alert.dto.AlertDeliveryLogPageResponse;
import com.wbdata.alert.service.AlertDeliveryService;
import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.enums.Permission;
import com.wbdata.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

@RestController
@RequestMapping({"/api/v1/alerts/deliveries", "/api/v1/groups/{groupId}/alerts/deliveries"})
@RequiredArgsConstructor
public class AlertDeliveryController {

    private final AlertDeliveryService deliveryService;

    @GetMapping
    public Result<AlertDeliveryLogPageResponse> listDeliveries(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @RequestParam(required = false) String eventType,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long ruleId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize) {
        return Result.success(deliveryService.listDeliveries(
                context.groupId(),
                eventType,
                status,
                ruleId,
                keyword,
                from,
                to,
                page,
                pageSize
        ));
    }
}

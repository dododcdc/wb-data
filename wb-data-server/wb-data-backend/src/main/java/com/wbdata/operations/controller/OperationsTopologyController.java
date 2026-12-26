package com.wbdata.operations.controller;

import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.enums.Permission;
import com.wbdata.common.Result;
import com.wbdata.operations.dto.OperationsTopologyResponse;
import com.wbdata.operations.service.OperationsTopologyService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping({"/api/v1/operations/topology", "/api/v1/groups/{groupId}/operations/topology"})
@RequiredArgsConstructor
public class OperationsTopologyController {

    private final OperationsTopologyService topologyService;

    @GetMapping
    public Result<OperationsTopologyResponse> getTopology(
            @RequireGroupAuth(Permission.OFFLINE_READ) GroupAuthContext context,
            @RequestParam(required = false) String branch,
            @RequestParam(required = false) String date) {
        return Result.success(topologyService.getTopology(context.groupId(), branch, date));
    }
}

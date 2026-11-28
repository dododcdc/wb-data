package com.wbdata.parameter.controller;

import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.enums.Permission;
import com.wbdata.common.dto.PageQuery;
import com.wbdata.group.dto.TransferOwnerRequest;
import com.wbdata.parameter.dto.CreateParameterGroupRequest;
import com.wbdata.parameter.dto.ParameterPreviewRequest;
import com.wbdata.parameter.dto.UpdateParameterGroupRequest;
import com.wbdata.parameter.dto.UpdateParameterGroupSharingRequest;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

class ParameterGroupControllerPermissionTest {

    @Test
    void readsRequireParameterReadAndMutationsRequireParameterWriteAndSharingRequiresGroupSettings() throws Exception {
        Method list = ParameterGroupController.class.getMethod(
                "list", GroupAuthContext.class, PageQuery.class, String.class, Long.class);
        Method listShared = ParameterGroupController.class.getMethod(
                "listShared", GroupAuthContext.class, PageQuery.class, String.class);
        Method listAvailable = ParameterGroupController.class.getMethod(
                "listAvailable", GroupAuthContext.class, PageQuery.class, String.class);
        Method listShareTargets = ParameterGroupController.class.getMethod(
                "listShareTargets", GroupAuthContext.class);
        Method listOwners = ParameterGroupController.class.getMethod(
                "listOwners", GroupAuthContext.class);
        Method transferOwner = ParameterGroupController.class.getMethod(
                "transferOwner", GroupAuthContext.class, TransferOwnerRequest.class);
        Method create = ParameterGroupController.class.getMethod(
                "create", GroupAuthContext.class, CreateParameterGroupRequest.class);
        Method get = ParameterGroupController.class.getMethod(
                "get", GroupAuthContext.class, Long.class);
        Method update = ParameterGroupController.class.getMethod(
                "update", GroupAuthContext.class, Long.class, UpdateParameterGroupRequest.class);
        Method archive = ParameterGroupController.class.getMethod(
                "archive", GroupAuthContext.class, Long.class);
        Method restore = ParameterGroupController.class.getMethod(
                "restore", GroupAuthContext.class, Long.class);
        Method getSharing = ParameterGroupController.class.getMethod(
                "getSharing", GroupAuthContext.class, Long.class);
        Method updateSharing = ParameterGroupController.class.getMethod(
                "updateSharing", GroupAuthContext.class, Long.class, UpdateParameterGroupSharingRequest.class);
        Method preview = ParameterGroupController.class.getMethod(
                "preview", GroupAuthContext.class, Long.class, ParameterPreviewRequest.class);

        assertThat(auth(list).value()).isEqualTo(Permission.PARAMETER_READ);
        assertThat(auth(listShared).value()).isEqualTo(Permission.PARAMETER_READ);
        assertThat(auth(listAvailable).value()).isEqualTo(Permission.PARAMETER_READ);
        assertThat(auth(listOwners).value()).isEqualTo(Permission.PARAMETER_READ);
        assertThat(auth(get).value()).isEqualTo(Permission.PARAMETER_READ);
        assertThat(auth(getSharing).value()).isEqualTo(Permission.PARAMETER_READ);
        assertThat(auth(preview).value()).isEqualTo(Permission.PARAMETER_READ);
        assertThat(auth(create).value()).isEqualTo(Permission.PARAMETER_WRITE);
        assertThat(auth(transferOwner).value()).isEqualTo(Permission.PARAMETER_WRITE);
        assertThat(auth(update).value()).isEqualTo(Permission.PARAMETER_WRITE);
        assertThat(auth(archive).value()).isEqualTo(Permission.PARAMETER_WRITE);
        assertThat(auth(restore).value()).isEqualTo(Permission.PARAMETER_WRITE);
        assertThat(auth(listShareTargets).value()).isEqualTo(Permission.GROUP_SETTINGS);
        assertThat(auth(updateSharing).value()).isEqualTo(Permission.GROUP_SETTINGS);
    }

    private RequireGroupAuth auth(Method method) {
        return method.getParameters()[0].getAnnotation(RequireGroupAuth.class);
    }
}

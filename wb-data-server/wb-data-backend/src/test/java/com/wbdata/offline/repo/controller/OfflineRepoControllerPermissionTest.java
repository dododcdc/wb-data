package com.wbdata.offline.repo.controller;

import com.wbdata.auth.context.RequireGroupAuth;
import com.wbdata.auth.context.GroupAuthContext;
import com.wbdata.auth.enums.Permission;
import com.wbdata.offline.repo.dto.CommitCurrentFlowRequest;
import com.wbdata.offline.repo.dto.CommitRequest;
import com.wbdata.offline.repo.dto.CreateBranchRequest;
import com.wbdata.offline.repo.dto.DeleteBranchRequest;
import com.wbdata.offline.repo.dto.MergeBranchRequest;
import com.wbdata.offline.repo.dto.PushCurrentFlowRequest;
import com.wbdata.offline.repo.dto.PushRequest;
import com.wbdata.offline.repo.dto.SwitchBranchRequest;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

class OfflineRepoControllerPermissionTest {

    @Test
    void flowCommitAndFlowPush_keepOfflineWritePermission() throws Exception {
        Method commitMethod = OfflineRepoController.class.getMethod(
                "commitCurrentFlow",
                GroupAuthContext.class,
                CommitCurrentFlowRequest.class
        );
        Method pushMethod = OfflineRepoController.class.getMethod(
                "pushCurrentFlow",
                GroupAuthContext.class,
                PushCurrentFlowRequest.class
        );

        RequireGroupAuth commitAuth = (RequireGroupAuth) commitMethod.getParameters()[0].getAnnotations()[0];
        RequireGroupAuth pushAuth = (RequireGroupAuth) pushMethod.getParameters()[0].getAnnotations()[0];
        assertThat(commitAuth.value()).isEqualTo(Permission.OFFLINE_WRITE);
        assertThat(pushAuth.value()).isEqualTo(Permission.OFFLINE_WRITE);
    }

    @Test
    void repoCommit_andPush_requireGroupSettingsPermission() throws Exception {
        Method repoCommit = OfflineRepoController.class.getMethod(
                "commitRepo",
                GroupAuthContext.class,
                CommitRequest.class
        );
        Method push = OfflineRepoController.class.getMethod(
                "push",
                GroupAuthContext.class,
                PushRequest.class
        );

        RequireGroupAuth repoCommitAuth = (RequireGroupAuth) repoCommit.getParameters()[0].getAnnotations()[0];
        RequireGroupAuth pushAuth = (RequireGroupAuth) push.getParameters()[0].getAnnotations()[0];

        assertThat(repoCommitAuth.value()).isEqualTo(Permission.GROUP_SETTINGS);
        assertThat(pushAuth.value()).isEqualTo(Permission.GROUP_SETTINGS);
    }

    @Test
    void branchListAndSwitch_requireOfflineRead_createAndSyncRequireOfflineWrite_mergeAndDeleteRequireGroupSettings() throws Exception {
        Method list = OfflineRepoController.class.getMethod(
                "listBranches",
                GroupAuthContext.class
        );
        Method create = OfflineRepoController.class.getMethod(
                "createBranch",
                GroupAuthContext.class,
                CreateBranchRequest.class
        );
        Method switchBranch = OfflineRepoController.class.getMethod(
                "switchBranch",
                GroupAuthContext.class,
                SwitchBranchRequest.class
        );
        Method syncFromMain = OfflineRepoController.class.getMethod(
                "syncFromMain",
                GroupAuthContext.class
        );
        Method merge = OfflineRepoController.class.getMethod(
                "mergeBranch",
                GroupAuthContext.class,
                MergeBranchRequest.class
        );
        Method delete = OfflineRepoController.class.getMethod(
                "deleteBranch",
                GroupAuthContext.class,
                DeleteBranchRequest.class
        );

        assertThat(((RequireGroupAuth) list.getParameters()[0].getAnnotations()[0]).value()).isEqualTo(Permission.OFFLINE_READ);
        assertThat(((RequireGroupAuth) create.getParameters()[0].getAnnotations()[0]).value()).isEqualTo(Permission.OFFLINE_WRITE);
        assertThat(((RequireGroupAuth) switchBranch.getParameters()[0].getAnnotations()[0]).value()).isEqualTo(Permission.OFFLINE_READ);
        assertThat(((RequireGroupAuth) syncFromMain.getParameters()[0].getAnnotations()[0]).value()).isEqualTo(Permission.OFFLINE_WRITE);
        assertThat(((RequireGroupAuth) merge.getParameters()[0].getAnnotations()[0]).value()).isEqualTo(Permission.GROUP_SETTINGS);
        assertThat(((RequireGroupAuth) delete.getParameters()[0].getAnnotations()[0]).value()).isEqualTo(Permission.GROUP_SETTINGS);
    }

    @Test
    void repoTreeChildrenAndSearch_requireOfflineReadPermission() throws Exception {
        Method children = OfflineRepoController.class.getMethod(
                "getRepoTreeChildren",
                GroupAuthContext.class,
                String.class,
                String.class,
                boolean.class,
                boolean.class
        );
        Method search = OfflineRepoController.class.getMethod(
                "searchRepoTree",
                GroupAuthContext.class,
                String.class,
                String.class,
                boolean.class,
                int.class
        );

        assertThat(((RequireGroupAuth) children.getParameters()[0].getAnnotations()[0]).value())
                .isEqualTo(Permission.OFFLINE_READ);
        assertThat(((RequireGroupAuth) search.getParameters()[0].getAnnotations()[0]).value())
                .isEqualTo(Permission.OFFLINE_READ);
    }
}

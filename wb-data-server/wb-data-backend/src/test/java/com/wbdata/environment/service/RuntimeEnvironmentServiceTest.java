package com.wbdata.environment.service;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wbdata.environment.dto.CreateRuntimeEnvironmentRequest;
import com.wbdata.environment.dto.RuntimeEnvironmentResponse;
import com.wbdata.environment.dto.UpdateRuntimeEnvironmentRequest;
import com.wbdata.environment.entity.WbRuntimeEnvironment;
import com.wbdata.environment.mapper.WbRuntimeEnvironmentMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RuntimeEnvironmentServiceTest {

    private WbRuntimeEnvironmentMapper environmentMapper;
    private EnvironmentUsagePort environmentUsagePort;
    private RuntimeEnvironmentService service;

    @BeforeEach
    void setUp() {
        environmentMapper = Mockito.mock(WbRuntimeEnvironmentMapper.class);
        environmentUsagePort = Mockito.mock(EnvironmentUsagePort.class);
        service = new RuntimeEnvironmentService(environmentMapper, environmentUsagePort);
    }

    @Test
    void createValidatesCodeAndPersistsNonProdEnvironment() {
        when(environmentMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(null);
        Mockito.doAnswer(inv -> {
            WbRuntimeEnvironment env = inv.getArgument(0);
            env.setId(10L);
            return 1;
        }).when(environmentMapper).insert(any(WbRuntimeEnvironment.class));

        RuntimeEnvironmentResponse created = service.create(1L, new CreateRuntimeEnvironmentRequest(
                "uat", "UAT 验收环境", "验收测试", 20, false));

        assertThat(created.id()).isEqualTo(10L);
        assertThat(created.code()).isEqualTo("uat");
        assertThat(created.isProd()).isFalse();
        assertThat(created.isBuiltin()).isFalse();
        assertThat(created.status()).isEqualTo("ACTIVE");
    }

    @Test
    void createRejectsInvalidCodeAndDuplicate() {
        assertThatThrownBy(() -> service.create(1L, new CreateRuntimeEnvironmentRequest(
                "UAT",
                "大写非法",
                null,
                20,
                false
        )))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("环境编码");

        WbRuntimeEnvironment existing = env(2L, "dev", false, true, true, "ACTIVE");
        when(environmentMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(existing);
        assertThatThrownBy(() -> service.create(1L, new CreateRuntimeEnvironmentRequest(
                "dev",
                "重复",
                null,
                20,
                false
        )))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("已存在");
    }

    @Test
    void archiveBlocksBuiltinProdAndInUseEnvironments() {
        WbRuntimeEnvironment prod = env(1L, "prod", true, false, true, "ACTIVE");
        WbRuntimeEnvironment dev = env(2L, "dev", false, true, true, "ACTIVE");
        WbRuntimeEnvironment uat = env(3L, "uat", false, false, false, "ACTIVE");

        when(environmentMapper.selectById(1L)).thenReturn(prod);
        assertThatThrownBy(() -> service.archive(1L, 1L))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("生产环境不可归档");

        when(environmentMapper.selectById(2L)).thenReturn(dev);
        assertThatThrownBy(() -> service.archive(2L, 1L))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("内置环境不可归档");

        when(environmentMapper.selectById(3L)).thenReturn(uat);
        when(environmentUsagePort.countActiveReferences("uat")).thenReturn(2L);
        assertThatThrownBy(() -> service.archive(3L, 1L))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("2 个启用中的分支同步");
    }

    @Test
    void updateRejectsMarkingProdAsDefaultDebugAndClearsPreviousWhenSwitching() {
        WbRuntimeEnvironment prod = env(1L, "prod", true, false, true, "ACTIVE");
        WbRuntimeEnvironment uat = env(3L, "uat", false, false, false, "ACTIVE");

        when(environmentMapper.selectById(1L)).thenReturn(prod);
        assertThatThrownBy(() -> service.update(1L, 1L, new UpdateRuntimeEnvironmentRequest("生产", null, 0, true)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("生产环境不能设为默认调试环境");

        when(environmentMapper.selectById(3L)).thenReturn(uat);
        RuntimeEnvironmentResponse updated = service.update(3L, 1L,
                new UpdateRuntimeEnvironmentRequest("UAT 验收", "说明", 30, true));

        assertThat(updated.isDefaultDebug()).isTrue();
        verify(environmentMapper).update(isNull(), any(Wrapper.class));
        verify(environmentMapper).updateById(uat);
    }

    @Test
    void listOrdersEnvironmentsAndMapsFields() {
        when(environmentMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(
                env(1L, "prod", true, false, true, "ACTIVE"),
                env(2L, "dev", false, true, true, "ACTIVE")
        ));
        List<RuntimeEnvironmentResponse> list = service.list("ACTIVE");
        assertThat(list).extracting(RuntimeEnvironmentResponse::code).containsExactly("prod", "dev");
    }

    private WbRuntimeEnvironment env(Long id, String code, boolean prod, boolean defaultDebug, boolean builtin, String status) {
        WbRuntimeEnvironment env = new WbRuntimeEnvironment();
        env.setId(id);
        env.setCode(code);
        env.setName(code.toUpperCase());
        env.setIsProd(prod);
        env.setIsDefaultDebug(defaultDebug);
        env.setIsBuiltin(builtin);
        env.setStatus(status);
        env.setSortOrder(10);
        return env;
    }
}

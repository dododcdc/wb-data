package com.wbdata.git.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wbdata.environment.service.EnvironmentUsagePort;
import com.wbdata.git.entity.WbGitSyncConfig;
import com.wbdata.git.mapper.WbGitSyncConfigMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class GitEnvironmentUsageAdapter implements EnvironmentUsagePort {

    private final WbGitSyncConfigMapper gitSyncConfigMapper;

    @Override
    public long countActiveReferences(String envCode) {
        Long count = gitSyncConfigMapper.selectCount(new LambdaQueryWrapper<WbGitSyncConfig>()
                .eq(WbGitSyncConfig::getEnvCode, envCode)
                .eq(WbGitSyncConfig::getEnabled, true));
        return count == null ? 0L : count;
    }
}

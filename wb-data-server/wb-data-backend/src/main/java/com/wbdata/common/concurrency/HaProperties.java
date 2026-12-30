package com.wbdata.common.concurrency;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Data
@Component
@ConfigurationProperties(prefix = "wbdata.ha")
public class HaProperties {

    /**
     * 是否启用多副本高可用共享协调（基于现有 MySQL：分布式租约锁、共享 SSO State、共享限流）。
     */
    private boolean enabled = true;

    /**
     * 是否在离线仓库写操作（RepoLockManager）上叠加跨副本 MySQL 互斥锁。
     */
    private boolean distributedRepoLockEnabled = true;

    /**
     * 离线仓库跨副本写锁等待超时（毫秒）。
     */
    private long repoLockWaitMillis = 15_000L;

    /**
     * 离线仓库跨副本写锁租约时长（秒），配合后台心跳续约防止长耗时推送中途失锁或节点宕机死锁。
     */
    private long repoLockLeaseSeconds = 120L;

    /**
     * 是否启用跨副本慢 SQL 取消信令（多副本部署开启；单机部署默认关闭以保持取消不存在查询直接返回 NOT_FOUND）。
     */
    private boolean remoteQueryCancelEnabled = false;

    /**
     * 活跃查询轮询跨副本取消信令的间隔（毫秒）。
     */
    private long queryCancelPollMillis = 500L;

    public boolean isDistributedRepoLockActive() {
        return enabled && distributedRepoLockEnabled;
    }

    public boolean isRemoteQueryCancelActive() {
        return enabled && remoteQueryCancelEnabled;
    }

    public Duration effectiveRepoLockLease() {
        return Duration.ofSeconds(Math.max(15L, repoLockLeaseSeconds));
    }

    public Duration effectiveRepoLockWait() {
        return Duration.ofMillis(Math.max(1_000L, repoLockWaitMillis));
    }
}

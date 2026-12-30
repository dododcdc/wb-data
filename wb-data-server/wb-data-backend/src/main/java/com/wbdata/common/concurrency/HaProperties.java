package com.wbdata.common.concurrency;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "wbdata.ha")
public class HaProperties {

    /**
     * 是否启用多副本高可用共享协调（基于现有 MySQL：分布式租约锁、共享 SSO State、共享限流、跨副本查询取消信令）。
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
     * 离线仓库跨副本写锁租约时长（秒），防止持有者意外宕机造成死锁。
     */
    private long repoLockLeaseSeconds = 120L;

    /**
     * 活跃查询轮询跨副本取消信令的间隔（毫秒）。
     */
    private long queryCancelPollMillis = 500L;
}

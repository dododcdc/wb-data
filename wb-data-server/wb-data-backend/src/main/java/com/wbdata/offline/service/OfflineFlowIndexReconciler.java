package com.wbdata.offline.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 应用启动后异步执行全项目组离线任务投影索引的增量对账（未变动文件按 mtime + size 跳过解析），
 * 避免万级任务规模下阻塞应用启动与端口就绪。
 */
@Slf4j
@Component
@Order(10)
@RequiredArgsConstructor
public class OfflineFlowIndexReconciler implements ApplicationRunner {

    private final OfflineFlowIndexService offlineFlowIndexService;

    @Override
    public void run(ApplicationArguments args) {
        ExecutorService executor = Executors.newFixedThreadPool(
                2,
                Thread.ofPlatform().daemon(true).name("offline-index-reconciler-", 0).factory()
        );
        executor.submit(() -> {
            try {
                offlineFlowIndexService.reconcileAllExistingGroupsAtStartup();
            } catch (RuntimeException ex) {
                log.warn("后台启动对账离线任务索引失败: {}", ex.getMessage(), ex);
            }
        });
        executor.shutdown();
    }
}

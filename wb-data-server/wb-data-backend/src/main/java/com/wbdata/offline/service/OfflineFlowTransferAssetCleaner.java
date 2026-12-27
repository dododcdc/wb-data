package com.wbdata.offline.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * 任务物理删除时清理 `transfers/<叶子目录名>/` 下归属本任务的 `.transfer.json` 配置。
 * 因 transfers 目录按叶子目录名而非完整父路径组织，同叶子名不同父目录的任务可能共享目录，
 * 故只删除 JSON `flowPath` 字段精确等于本任务 `flow.yaml` 仓库相对路径的文件。
 */
public class OfflineFlowTransferAssetCleaner {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public void deleteTransfersForFlow(Path repoPath, Path flowDir) throws IOException {
        Path transferDir = repoPath.resolve("transfers").resolve(flowDir.getFileName().toString());
        OfflineRepoPaths.assertNoSymlinks(repoPath, transferDir);
        if (!Files.exists(transferDir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isDirectory(transferDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("transfers 路径不是目录: " + transferDir);
        }

        String expectedFlowPath = repoPath.relativize(flowDir.resolve("flow.yaml")).toString().replace('\\', '/');
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(transferDir)) {
            for (Path file : stream) {
                String fileName = file.getFileName().toString();
                if (!fileName.endsWith(".transfer.json")) {
                    continue;
                }
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                JsonNode root = MAPPER.readTree(Files.readAllBytes(file));
                if (root == null || root.isMissingNode() || root.isNull()) {
                    throw new IOException("传输配置 JSON 为空或格式非法: " + file);
                }
                JsonNode flowPathNode = root.get("flowPath");
                if (flowPathNode != null && flowPathNode.isTextual()
                        && expectedFlowPath.equals(flowPathNode.textValue().replace('\\', '/'))) {
                    Files.delete(file);
                }
            }
        }

        // 仅当目录已清空时删除空目录；仍有其他任务或未匹配文件则保留
        try (DirectoryStream<Path> remaining = Files.newDirectoryStream(transferDir)) {
            if (!remaining.iterator().hasNext()) {
                Files.deleteIfExists(transferDir);
            }
        }
    }
}

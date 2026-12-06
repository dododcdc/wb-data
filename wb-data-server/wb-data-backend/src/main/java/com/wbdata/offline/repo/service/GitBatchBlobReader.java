package com.wbdata.offline.repo.service;

import com.wbdata.offline.repo.service.GitRepositoryOperations.GitException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 批量读取 `git cat-file --batch` 对象流的工具类，供仓库快照与分支摘要复用。
 */
public final class GitBatchBlobReader {

    public record BlobRequest(String path, String sha) {
    }

    private GitBatchBlobReader() {
    }

    public static List<String> readBlobs(Path repoPath,
                                         List<BlobRequest> blobs,
                                         long timeoutSeconds,
                                         boolean strict) {
        if (blobs == null || blobs.isEmpty()) {
            return List.of();
        }
        Process process;
        try {
            process = new ProcessBuilder("git", "-C", repoPath.toString(), "cat-file", "--batch").start();
        } catch (IOException ex) {
            if (strict) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 命令执行失败: " + ex.getMessage(), ex);
            }
            throw new IllegalStateException("启动 git cat-file --batch 失败", ex);
        }

        CompletableFuture<Void> stdinFuture = CompletableFuture.runAsync(() -> {
            try (OutputStream stdin = process.getOutputStream()) {
                for (BlobRequest blob : blobs) {
                    stdin.write((blob.sha() + "\n").getBytes(StandardCharsets.UTF_8));
                }
                stdin.flush();
            } catch (IOException ex) {
                throw new IllegalStateException("写入 git cat-file --batch 输入失败", ex);
            }
        });
        CompletableFuture<byte[]> stderrFuture = CompletableFuture.supplyAsync(() -> {
            try (InputStream stderr = process.getErrorStream()) {
                return stderr.readAllBytes();
            } catch (IOException ex) {
                return new byte[0];
            }
        });

        List<String> contents = new ArrayList<>(blobs.size());
        try (BufferedInputStream stdout = new BufferedInputStream(process.getInputStream())) {
            for (BlobRequest blob : blobs) {
                String header = readAsciiLine(stdout);
                if (header == null) {
                    if (strict) {
                        throw new IllegalStateException("git cat-file --batch 输出提前结束: " + blob.path());
                    }
                    break;
                }
                String[] parts = header.split("\\s+");
                if (parts.length == 2 && "missing".equals(parts[1])) {
                    if (strict) {
                        throw new GitException("Git 提交中缺少对象: " + blob.path() + " (" + blob.sha() + ")");
                    }
                    contents.add("");
                    continue;
                }
                if (parts.length < 3 || "missing".equals(parts[1])) {
                    if (strict) {
                        throw new GitException("Git 提交中缺少对象: " + blob.path() + " (" + blob.sha() + ")");
                    }
                    break;
                }
                int size = Integer.parseInt(parts[2]);
                byte[] bytes = stdout.readNBytes(size);
                if (bytes.length != size) {
                    if (strict) {
                        throw new IllegalStateException("读取 Git 对象内容不完整: " + blob.path());
                    }
                    break;
                }
                int trailingNewline = stdout.read();
                if (strict && trailingNewline != '\n') {
                    throw new IllegalStateException("git cat-file --batch 对象分隔符异常: " + blob.path());
                }
                contents.add(new String(bytes, StandardCharsets.UTF_8));
            }
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                if (strict) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 命令执行超时");
                }
                throw new IllegalStateException("执行 git cat-file --batch 超时");
            }
            stdinFuture.join();
            byte[] stderr = stderrFuture.join();
            if (process.exitValue() != 0) {
                String errMsg = new String(stderr, StandardCharsets.UTF_8).trim();
                if (strict) {
                    throw new GitException(GitRepositoryOperations.sanitizeGitOutput(errMsg, java.util.Map.of()));
                }
                throw new IllegalStateException("执行 git cat-file --batch 失败: " + errMsg);
            }
            return contents;
        } catch (IOException ex) {
            process.destroyForcibly();
            if (strict) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 命令执行失败: " + ex.getMessage(), ex);
            }
            throw new IllegalStateException("读取 git cat-file --batch 输出失败", ex);
        } catch (InterruptedException ex) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            if (strict) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Git 命令被中断", ex);
            }
            throw new IllegalStateException("执行 git cat-file --batch 被中断", ex);
        }
    }

    private static String readAsciiLine(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(64);
        int b;
        boolean readAny = false;
        while ((b = in.read()) != -1) {
            readAny = true;
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                buffer.write(b);
            }
        }
        return readAny ? buffer.toString(StandardCharsets.US_ASCII) : null;
    }
}

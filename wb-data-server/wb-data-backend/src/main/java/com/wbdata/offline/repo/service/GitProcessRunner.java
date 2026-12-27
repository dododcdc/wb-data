package com.wbdata.offline.repo.service;

import org.springframework.lang.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 执行本地 git 子进程并统一处理并发流排空与超时销毁。
 */
public final class GitProcessRunner {

    private GitProcessRunner() {
    }

    public static ExecutionResult execute(Path repoPath,
                                          boolean noOptionalLocks,
                                          @Nullable Map<String, String> env,
                                          @Nullable String stdinInput,
                                          boolean mergeStderr,
                                          long timeoutSeconds,
                                          String... args) throws ExecutionFailureException {
        List<String> command = new ArrayList<>(args.length + 4);
        command.add("git");
        if (noOptionalLocks) {
            command.add("--no-optional-locks");
        }
        command.add("-C");
        command.add(repoPath.toString());
        command.addAll(List.of(args));
        String commandLine = String.join(" ", command);

        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            if (mergeStderr) {
                builder.redirectErrorStream(true);
            }
            if (env != null && !env.isEmpty()) {
                builder.environment().putAll(env);
            }
            Process process = builder.start();

            CompletableFuture<byte[]> stdoutFuture = readStreamAsync(process.getInputStream());
            if (mergeStderr) {
                writeStdin(process, stdinInput);
                waitOrDestroy(process, timeoutSeconds, commandLine);
                return new ExecutionResult(process.exitValue(), joinStream(stdoutFuture), new byte[0]);
            }

            CompletableFuture<byte[]> stderrFuture = readStreamAsync(process.getErrorStream());
            writeStdin(process, stdinInput);
            waitOrDestroy(process, timeoutSeconds, commandLine);
            return new ExecutionResult(process.exitValue(), joinStream(stdoutFuture), joinStream(stderrFuture));
        } catch (IOException ex) {
            throw new ExecutionFailureException(FailureKind.IO_ERROR, commandLine, ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ExecutionFailureException(FailureKind.INTERRUPTED, commandLine, ex);
        }
    }

    private static CompletableFuture<byte[]> readStreamAsync(InputStream stream) {
        return CompletableFuture.supplyAsync(() -> {
            try (InputStream in = stream) {
                return in.readAllBytes();
            } catch (IOException ex) {
                return new byte[0];
            }
        });
    }

    private static void writeStdin(Process process, @Nullable String stdinInput) throws IOException {
        try (OutputStream stdin = process.getOutputStream()) {
            if (stdinInput != null) {
                stdin.write(stdinInput.getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private static byte[] joinStream(CompletableFuture<byte[]> future) {
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            return new byte[0];
        } catch (Exception ex) {
            future.cancel(true);
            return new byte[0];
        }
    }

    private static void waitOrDestroy(Process process, long timeoutSeconds, String commandLine)
            throws InterruptedException, ExecutionFailureException {
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            java.util.List<ProcessHandle> descendants = process.descendants().toList();
            process.destroyForcibly();
            for (ProcessHandle handle : descendants) {
                handle.destroyForcibly();
            }
            try {
                process.getInputStream().close();
                process.getErrorStream().close();
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // Best-effort stream close to unblock reader threads.
            }
            process.waitFor(5, TimeUnit.SECONDS);
            throw new ExecutionFailureException(FailureKind.TIMEOUT, commandLine, null);
        }
    }

    public enum FailureKind {
        TIMEOUT,
        IO_ERROR,
        INTERRUPTED
    }

    public record ExecutionResult(int exitCode, byte[] stdout, byte[] stderr) {
    }

    public static final class ExecutionFailureException extends Exception {
        private final FailureKind kind;
        private final String commandLine;

        private ExecutionFailureException(FailureKind kind, String commandLine, @Nullable Throwable cause) {
            super(commandLine, cause);
            this.kind = kind;
            this.commandLine = commandLine;
        }

        public FailureKind kind() {
            return kind;
        }

        public String commandLine() {
            return commandLine;
        }
    }
}

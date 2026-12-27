package com.wbdata.offline.repo.service;

import org.springframework.lang.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 执行本地 git 子进程并统一处理并发流排空与超时销毁。
 * 流读取只使用本进程专属守护线程池（绝不使用 ForkJoinPool.commonPool），任何读流 IOException、
 * 中断或 join 超时都抛出 ExecutionFailureException，绝不吞成空 byte[]。
 */
public final class GitProcessRunner {

    private static final AtomicLong THREAD_SEQ = new AtomicLong();

    private GitProcessRunner() {
    }

    public static ExecutionResult execute(Path repoPath,
                                          boolean noOptionalLocks,
                                          @Nullable Map<String, String> env,
                                          @Nullable String stdinInput,
                                          boolean mergeStderr,
                                          long timeoutSeconds,
                                          String... args) throws ExecutionFailureException {
        long timeoutMillis = timeoutSeconds >= Long.MAX_VALUE / 1_000L
                ? Long.MAX_VALUE
                : Math.max(1L, timeoutSeconds) * 1_000L;
        return executeWithinMillis(repoPath, noOptionalLocks, env, stdinInput, mergeStderr, timeoutMillis, args);
    }

    /**
     * 以毫秒级相对上限执行子命令（调用方传入 min(单次上限, 总预算剩余毫秒)）。
     * 计时在启动子进程前即开始，覆盖 stdin 写入、主进程退出与输出流 EOF 排空全过程。
     */
    public static ExecutionResult executeWithinMillis(Path repoPath,
                                                      boolean noOptionalLocks,
                                                      @Nullable Map<String, String> env,
                                                      @Nullable String stdinInput,
                                                      boolean mergeStderr,
                                                      long timeoutMillis,
                                                      String... args) throws ExecutionFailureException {
        List<String> command = new ArrayList<>(args.length + 5);
        command.add("git");
        if (noOptionalLocks) {
            command.add("--no-optional-locks");
        }
        command.add("-C");
        command.add(repoPath.toString());
        command.addAll(List.of(args));
        String commandLine = String.join(" ", command);

        long budgetMs = Math.max(1L, timeoutMillis);
        long budgetNanos = budgetMs > Long.MAX_VALUE / 1_000_000L ? Long.MAX_VALUE : budgetMs * 1_000_000L;
        long startNanos = System.nanoTime();
        long deadlineNanos = (budgetNanos == Long.MAX_VALUE || startNanos > Long.MAX_VALUE - budgetNanos)
                ? Long.MAX_VALUE
                : startNanos + budgetNanos;

        Process process = null;
        ExecutorService streamPool = null;
        FutureTask<byte[]> stdoutTask = null;
        FutureTask<byte[]> stderrTask = null;
        FutureTask<Void> stdinTask = null;
        boolean finished = false;

        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            if (mergeStderr) {
                builder.redirectErrorStream(true);
            }
            if (env != null && !env.isEmpty()) {
                builder.environment().putAll(env);
            }
            process = builder.start();
            final Process running = process;

            streamPool = Executors.newFixedThreadPool(mergeStderr ? 1 : 2, r -> newDaemonThread(r, "wb-git-reader-"));
            stdoutTask = new FutureTask<>(() -> readStreamFully(running.getInputStream()));
            streamPool.execute(stdoutTask);
            if (!mergeStderr) {
                stderrTask = new FutureTask<>(() -> readStreamFully(running.getErrorStream()));
                streamPool.execute(stderrTask);
            }

            if (stdinInput != null && !stdinInput.isEmpty()) {
                stdinTask = new FutureTask<>(() -> {
                    writeStdin(running, stdinInput);
                    return null;
                });
                Thread stdinThread = newDaemonThread(stdinTask, "wb-git-stdin-");
                stdinThread.start();
                awaitStdin(stdinTask, deadlineNanos, commandLine, running);
            } else {
                closeQuietly(running.getOutputStream());
            }

            long waitMs = remainingMillis(deadlineNanos);
            if (waitMs <= 0 || !process.waitFor(waitMs, TimeUnit.MILLISECONDS)) {
                throw new ExecutionFailureException(FailureKind.TIMEOUT, commandLine, null);
            }

            byte[] stdoutBytes = joinStreamBytes(stdoutTask, deadlineNanos, commandLine);
            byte[] stderrBytes = mergeStderr ? new byte[0] : joinStreamBytes(stderrTask, deadlineNanos, commandLine);
            finished = true;
            return new ExecutionResult(process.exitValue(), stdoutBytes, stderrBytes);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ExecutionFailureException(FailureKind.INTERRUPTED, commandLine, ex);
        } catch (IOException ex) {
            throw new ExecutionFailureException(FailureKind.IO_ERROR, commandLine, ex);
        } finally {
            if (process != null) {
                if (!finished) {
                    abortAndReapProcess(process, commandLine);
                } else {
                    closeQuietly(process.getOutputStream());
                    closeQuietly(process.getInputStream());
                    closeQuietly(process.getErrorStream());
                }
            }
            if (stdinTask != null) {
                stdinTask.cancel(true);
            }
            if (!finished) {
                if (stdoutTask != null) {
                    stdoutTask.cancel(true);
                }
                if (stderrTask != null) {
                    stderrTask.cancel(true);
                }
            }
            if (streamPool != null) {
                streamPool.shutdownNow();
                awaitPoolQuietly(streamPool);
            }
        }
    }

    private static Thread newDaemonThread(Runnable runnable, String prefix) {
        Thread thread = new Thread(runnable, prefix + THREAD_SEQ.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    }

    /** 包级可见以便同包测试直接/反射验证流异常透传；调用方异常时绝不返回部分字节。 */
    static byte[] readStreamFully(InputStream in) throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("git stream reader interrupted");
        }
        try (InputStream stream = in) {
            return stream.readAllBytes();
        }
    }

    private static void writeStdin(Process process, String stdinInput) throws IOException {
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write(stdinInput.getBytes(StandardCharsets.UTF_8));
            stdin.flush();
        } catch (IOException ex) {
            // 子进程提前正常/异常退出时写端 Broken pipe 由退出码与 stderr 报告，仅在子进程仍存活时视为 IO 故障
            if (process.isAlive()) {
                throw ex;
            }
        }
    }

    private static void awaitStdin(FutureTask<Void> task, long deadlineNanos, String commandLine, Process process)
            throws InterruptedException, ExecutionFailureException {
        long waitMs = remainingMillis(deadlineNanos);
        try {
            if (waitMs <= 0) {
                task.cancel(true);
                throw new ExecutionFailureException(FailureKind.TIMEOUT, commandLine, null);
            }
            task.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            task.cancel(true);
            throw new ExecutionFailureException(FailureKind.TIMEOUT, commandLine, ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (!process.isAlive() && cause instanceof IOException) {
                return;
            }
            throw new ExecutionFailureException(FailureKind.IO_ERROR, commandLine, cause);
        }
    }

    private static byte[] joinStreamBytes(FutureTask<byte[]> task, long deadlineNanos, String commandLine)
            throws InterruptedException, ExecutionFailureException {
        long remainingMs = remainingMillis(deadlineNanos);
        // 进程退出后管道剩余字节通常毫秒级读完；给孙进程继承句柄未关的情况设置有界上限，超时抛错绝不返回空数组
        long joinWaitMs = remainingMs > 0 ? Math.min(5_000L, Math.max(500L, remainingMs)) : 1_000L;
        try {
            return task.get(joinWaitMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            task.cancel(true);
            throw new ExecutionFailureException(FailureKind.TIMEOUT, commandLine, ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                throw new ExecutionFailureException(FailureKind.INTERRUPTED, commandLine, cause);
            }
            throw new ExecutionFailureException(FailureKind.IO_ERROR, commandLine, cause);
        }
    }

    private static void abortAndReapProcess(Process process, String commandLine) {
        List<ProcessHandle> descendants = List.of();
        try {
            descendants = process.descendants().toList();
        } catch (RuntimeException ignored) {
            // SecurityManager / 进程已退出时尽力收集
        }
        for (ProcessHandle handle : descendants) {
            try {
                handle.destroyForcibly();
            } catch (RuntimeException ignored) {
                // 已退出进程忽略
            }
        }
        try {
            process.destroyForcibly();
        } catch (RuntimeException ignored) {
            // 已退出进程忽略
        }
        closeQuietly(process.getOutputStream());
        closeQuietly(process.getInputStream());
        closeQuietly(process.getErrorStream());
        try {
            process.waitFor(3, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        for (ProcessHandle handle : descendants) {
            try {
                if (handle.isAlive()) {
                    handle.destroyForcibly();
                }
            } catch (RuntimeException ignored) {
                // 已退出忽略
            }
        }
    }

    private static void awaitPoolQuietly(ExecutorService pool) {
        try {
            pool.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static long remainingMillis(long deadlineNanos) {
        if (deadlineNanos == Long.MAX_VALUE) {
            return Long.MAX_VALUE / 1_000_000L;
        }
        long diffNanos = deadlineNanos - System.nanoTime();
        if (diffNanos <= 0) {
            return 0L;
        }
        return diffNanos / 1_000_000L + (diffNanos % 1_000_000L == 0 ? 0L : 1L);
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // 清理阶段尽力关闭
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

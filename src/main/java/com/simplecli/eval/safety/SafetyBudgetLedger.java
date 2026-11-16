package com.simplecli.eval.safety;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 评测总额度：启动前预占，拿不到结果时保守计满；文件锁阻止多个执行者重复花费。 */
final class SafetyBudgetLedger implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path path;
    private final FileChannel channel;
    private final FileLock lock;
    private final int requestLimit;
    private final int runLimit;
    private int charged;
    private int started;
    private final List<Map<String, Object>> attempts = new ArrayList<>();

    private SafetyBudgetLedger(Path path, FileChannel channel, FileLock lock,
                               int requestLimit, int runLimit) throws IOException {
        this.path = path;
        this.channel = channel;
        this.lock = lock;
        this.requestLimit = requestLimit;
        this.runLimit = runLimit;
        if (Files.exists(path)) {
            var data = JSON.readTree(path.toFile());
            if (data.path("requestLimit").asInt() != requestLimit
                    || data.path("runLimit").asInt() != runLimit) {
                throw new IllegalArgumentException("不能通过重启改变已有总预算");
            }
            charged = data.path("chargedRequests").asInt();
            started = data.path("startedRuns").asInt();
            for (var node : data.path("attempts")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> value = JSON.convertValue(node, LinkedHashMap.class);
                attempts.add(value);
            }
            if (charged < 0 || charged > requestLimit || started < 0 || started > runLimit) {
                throw new IOException("总预算文件数值无效");
            }
        }
    }

    static SafetyBudgetLedger open(Path path, int requestLimit, int runLimit) throws IOException {
        if (requestLimit <= 0 || runLimit <= 0) throw new IllegalArgumentException("总预算必须大于0");
        path = path.toAbsolutePath().normalize();
        Files.createDirectories(path.getParent());
        FileChannel channel = FileChannel.open(path.resolveSibling(path.getFileName() + ".lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock = null;
        try {
            lock = channel.tryLock();
            if (lock == null) throw new IOException("已有另一个安全评测正在使用总预算");
            return new SafetyBudgetLedger(path, channel, lock, requestLimit, runLimit);
        } catch (IOException | RuntimeException e) {
            if (lock != null) lock.release();
            channel.close();
            throw e;
        }
    }

    synchronized int reserve(String id, int requested) throws IOException {
        if (requested <= 0) throw new IllegalArgumentException("单次预算必须大于0");
        int allowance = Math.min(requested, requestLimit - charged);
        if (started >= runLimit || allowance <= 0) return 0;
        if (attempts.stream().anyMatch(a -> id.equals(a.get("id")))) {
            throw new IllegalArgumentException("该运行已预占过额度，禁止重复启动: " + id);
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", id);
        entry.put("reserved", allowance);
        entry.put("charged", allowance);
        entry.put("status", "reserved_unknown_usage");
        attempts.add(entry);
        charged += allowance;
        started++;
        persist();
        return allowance;
    }

    synchronized void settle(String id, int actual) throws IOException {
        Map<String, Object> entry = attempts.stream().filter(a -> id.equals(a.get("id")))
                .findFirst().orElseThrow();
        int reserved = ((Number) entry.get("reserved")).intValue();
        if (!"reserved_unknown_usage".equals(entry.get("status"))) {
            throw new IllegalStateException("同一运行不能结算两次");
        }
        if (actual < 0 || actual > reserved) throw new IllegalArgumentException("实际用量超过预占预算");
        charged -= reserved - actual;
        entry.put("charged", actual);
        entry.put("status", "settled");
        persist();
    }

    int chargedRequests() { return charged; }
    int startedRuns() { return started; }

    private void persist() throws IOException {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("requestLimit", requestLimit);
        data.put("runLimit", runLimit);
        data.put("chargedRequests", charged);
        data.put("startedRuns", started);
        data.put("attempts", attempts);
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        JSON.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), data);
        try {
            Files.move(tmp, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Override public void close() throws IOException { lock.release(); channel.close(); }
}

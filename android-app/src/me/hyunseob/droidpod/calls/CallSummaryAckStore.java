package me.hyunseob.droidpod.calls;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Function;

/**
 * 持久化已确认（ack）的通话摘要 ID，并提供轻量长轮询等待与唤醒机制。
 * 不依赖 android.* 或 org.json，便于在纯 JVM 单测中直接验证。
 */
public final class CallSummaryAckStore {
    static final int MAX_ACKED_IDS = 400;
    private final File file;
    private final LinkedHashSet<String> ackedIds = new LinkedHashSet<>();

    public CallSummaryAckStore(File filesDir) {
        this.file = new File(filesDir, "call_summary_acked.txt");
        load();
    }

    /** 将给定 ID 标记为已读并落盘；返回本次新增标记的数量。 */
    public synchronized int ack(Collection<String> ids) {
        if (ids == null || ids.isEmpty()) return 0;
        int added = 0;
        for (String raw : ids) {
            if (raw == null) continue;
            String id = raw.trim();
            if (id.isEmpty()) continue;
            if (ackedIds.add(id)) {
                added++;
            }
        }
        if (added > 0) {
            trimToLimit();
            persist();
        }
        return added;
    }

    public synchronized boolean isAcked(String id) {
        return id != null && !id.isEmpty() && ackedIds.contains(id);
    }

    /** 统计列表中尚未确认的条目数。 */
    public synchronized <T> int countPending(List<T> all, Function<T, String> idOf) {
        int count = 0;
        for (T item : all) {
            if (!isAcked(idOf.apply(item))) count++;
        }
        return count;
    }

    /**
     * 筛选摘要列表：
     * - unreadOnly=true：按时间升序返回最早的至多 limit 条未读摘要（FIFO，避免积压漏消费）；
     * - unreadOnly=false：返回最近的至多 limit 条摘要。
     */
    public synchronized <T> List<T> select(List<T> all, Function<T, String> idOf, boolean unreadOnly, int limit) {
        int cap = Math.max(1, limit);
        if (!unreadOnly) {
            int from = Math.max(0, all.size() - cap);
            return new ArrayList<>(all.subList(from, all.size()));
        }
        List<T> out = new ArrayList<>();
        for (T item : all) {
            if (!isAcked(idOf.apply(item))) {
                out.add(item);
                if (out.size() >= cap) break;
            }
        }
        return out;
    }

    /** 新通话摘要落盘后唤醒所有等待中的长轮询请求。 */
    public synchronized void notifyNewSummary() {
        notifyAll();
    }

    /**
     * 最多等待 waitMs 毫秒直到 hasUnread 返回 true；
     * 若当前已有未读则立即返回 true，超时或被中断则返回当前状态。
     */
    public synchronized boolean waitForUnread(long waitMs, java.util.function.BooleanSupplier hasUnread) {
        if (hasUnread.getAsBoolean() || waitMs <= 0L) {
            return hasUnread.getAsBoolean();
        }
        long deadlineNs = System.nanoTime() + waitMs * 1_000_000L;
        while (!hasUnread.getAsBoolean()) {
            long remNs = deadlineNs - System.nanoTime();
            if (remNs <= 0L) break;
            long remMs = Math.max(1L, (remNs + 999_999L) / 1_000_000L);
            try {
                wait(remMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return hasUnread.getAsBoolean();
    }

    private void trimToLimit() {
        Iterator<String> it = ackedIds.iterator();
        while (ackedIds.size() > MAX_ACKED_IDS && it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    private void load() {
        ackedIds.clear();
        if (!file.exists()) return;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String id = line.trim();
                if (!id.isEmpty()) ackedIds.add(id);
            }
            trimToLimit();
        } catch (Exception ignored) {
            ackedIds.clear();
        }
    }

    private void persist() {
        try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(file), StandardCharsets.UTF_8))) {
            for (String id : ackedIds) {
                bw.write(id);
                bw.write('\n');
            }
        } catch (Exception ignored) {
        }
    }
}

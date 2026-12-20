package me.hyunseob.droidpod.calls;

import android.content.Context;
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
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Local call history persisted as JSON lines under app files dir. */
public final class CallHistory {
    private static final int MAX_ENTRIES = 200;
    private final File file;
    private final List<Entry> entries = new ArrayList<>();
    private final CallSummaryAckStore ackStore;

    public CallHistory(Context ctx) {
        File dir = ctx.getApplicationContext().getFilesDir();
        file = new File(dir, "call_history.jsonl");
        ackStore = new CallSummaryAckStore(dir);
        load();
    }

    public static final class Entry {
        public final String id;
        public final String number;
        public final String name;
        public final String direction;
        public final String mode;
        public final long startedAt;
        public final long endedAt;
        public final int durationSec;
        public final String status;
        public final String endReason;
        public final boolean takeover;
        public final String goal;
        public final String taskKind;
        public final String summaryBrief;
        public final JSONObject extracted;
        public final JSONArray transcript;
        public final JSONObject diagnostics;

        public Entry(JSONObject o) {
            id = o.optString("id", "");
            number = o.optString("number", "");
            name = o.optString("name", "");
            direction = o.optString("direction", "");
            mode = o.optString("mode", "");
            startedAt = o.optLong("started_at", 0L);
            endedAt = o.optLong("ended_at", 0L);
            durationSec = o.optInt("duration_sec", 0);
            status = o.optString("status", "");
            endReason = o.optString("end_reason", "");
            takeover = o.optBoolean("takeover", false);
            goal = o.optString("goal", "");
            taskKind = o.optString("task_kind", "");
            summaryBrief = o.optString("summary_brief", "");
            extracted = o.optJSONObject("extracted");
            transcript = o.optJSONArray("transcript");
            diagnostics = o.optJSONObject("diagnostics");
        }

        public JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("number", number);
            o.put("name", name);
            o.put("direction", direction);
            o.put("mode", mode);
            o.put("started_at", startedAt);
            o.put("ended_at", endedAt);
            o.put("duration_sec", durationSec);
            o.put("status", status);
            if (!endReason.isEmpty()) o.put("end_reason", endReason);
            o.put("takeover", takeover);
            o.put("goal", goal);
            if (!taskKind.isEmpty()) o.put("task_kind", taskKind);
            if (!summaryBrief.isEmpty()) o.put("summary_brief", summaryBrief);
            if (extracted != null) o.put("extracted", extracted);
            if (transcript != null) o.put("transcript", transcript);
            if (diagnostics != null) o.put("diagnostics", diagnostics);
            return o;
        }
    }

    public synchronized List<Entry> recent(int limit) {
        int from = Math.max(0, entries.size() - limit);
        return Collections.unmodifiableList(new ArrayList<>(entries.subList(from, entries.size())));
    }

    public void append(Entry entry) {
        synchronized (this) {
            entries.add(entry);
            while (entries.size() > MAX_ENTRIES) entries.remove(0);
            persist();
        }
        ackStore.notifyNewSummary();
    }

    /** 清空全部本地通话记录并落盘，不影响摘要已读记录（ackStore）。 */
    public synchronized int clearAll() {
        int n = entries.size();
        if (n == 0) return 0;
        entries.clear();
        persist();
        return n;
    }

    /** 按 ID 删除单条本地通话记录并落盘。 */
    public synchronized boolean deleteById(String id) {
        if (id == null || id.isEmpty()) return false;
        boolean removed = entries.removeIf(e -> id.equals(e.id));
        if (removed) persist();
        return removed;
    }

    /** 标记指定通话摘要为已读并返回本次新增确认条数。 */
    public int ackSummaries(Collection<String> ids) {
        return ackStore.ack(ids);
    }

    /** 当前未确认摘要数量（先快照再查 ackStore，避免嵌套两把锁）。 */
    public int pendingSummaryCount() {
        List<Entry> snapshot;
        synchronized (this) {
            snapshot = new ArrayList<>(entries);
        }
        return ackStore.countPending(snapshot, e -> e.id);
    }

    /** 最多阻塞等待 waitMs 毫秒直到出现未确认摘要。 */
    public boolean waitForUnreadSummary(long waitMs) {
        return ackStore.waitForUnread(waitMs, () -> pendingSummaryCount() > 0);
    }

    /** 返回摘要 JSON 数组（unreadOnly=true 时按 FIFO 返回未读）。 */
    public JSONArray summariesJsonArray(boolean unreadOnly, int limit) throws Exception {
        List<Entry> snapshot;
        synchronized (this) {
            snapshot = new ArrayList<>(entries);
        }
        List<Entry> selected = ackStore.select(snapshot, e -> e.id, unreadOnly, limit);
        JSONArray arr = new JSONArray();
        for (Entry e : selected) arr.put(e.toJson());
        return arr;
    }

    private void load() {
        entries.clear();
        if (!file.exists()) return;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                entries.add(new Entry(new JSONObject(line)));
            }
        } catch (Exception ignored) {
            entries.clear();
        }
    }

    private void persist() {
        try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(file), StandardCharsets.UTF_8))) {
            for (Entry e : entries) {
                bw.write(e.toJson().toString());
                bw.write('\n');
            }
        } catch (Exception ignored) {
        }
    }

    public JSONArray toJsonArray(int limit) throws Exception {
        JSONArray arr = new JSONArray();
        for (Entry e : recent(limit)) arr.put(e.toJson());
        return arr;
    }
}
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
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Local call history persisted as JSON lines under app files dir. */
public final class CallHistory {
    private static final int MAX_ENTRIES = 200;
    private final File file;
    private final List<Entry> entries = new ArrayList<>();

    public CallHistory(Context ctx) {
        file = new File(ctx.getApplicationContext().getFilesDir(), "call_history.jsonl");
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
            if (transcript != null) o.put("transcript", transcript);
            if (diagnostics != null) o.put("diagnostics", diagnostics);
            return o;
        }
    }

    public synchronized List<Entry> recent(int limit) {
        int from = Math.max(0, entries.size() - limit);
        return Collections.unmodifiableList(new ArrayList<>(entries.subList(from, entries.size())));
    }

    public synchronized void append(Entry entry) {
        entries.add(entry);
        while (entries.size() > MAX_ENTRIES) entries.remove(0);
        persist();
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
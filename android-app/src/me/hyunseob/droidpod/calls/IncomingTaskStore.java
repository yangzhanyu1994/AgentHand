package me.hyunseob.droidpod.calls;

import android.content.Context;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** 专项来电接听任务持久化存储（SharedPreferences JSON）。 */
public final class IncomingTaskStore {
    private static final String PREFS = "droidpod_incoming_tasks";
    private static final String KEY_TASKS = "tasks";

    private final Context app;

    public IncomingTaskStore(Context ctx) {
        app = ctx.getApplicationContext();
    }

    public synchronized List<CallPolicy.IncomingTaskRule> list() {
        return new ArrayList<>(readAll());
    }

    public synchronized CallPolicy.IncomingTaskRule get(String id) {
        if (id == null) return null;
        for (CallPolicy.IncomingTaskRule t : readAll()) {
            if (id.equals(t.id)) return t;
        }
        return null;
    }

    public synchronized void add(CallPolicy.IncomingTaskRule task) {
        List<CallPolicy.IncomingTaskRule> tasks = readAll();
        tasks.add(0, task);
        writeAll(tasks);
    }

    public synchronized boolean update(CallPolicy.IncomingTaskRule updated) {
        if (updated == null || updated.id.isEmpty()) return false;
        List<CallPolicy.IncomingTaskRule> tasks = readAll();
        for (int i = 0; i < tasks.size(); i++) {
            if (updated.id.equals(tasks.get(i).id)) {
                tasks.set(i, updated);
                writeAll(tasks);
                return true;
            }
        }
        return false;
    }

    public synchronized boolean setEnabled(String id, boolean enabled) {
        List<CallPolicy.IncomingTaskRule> tasks = readAll();
        for (int i = 0; i < tasks.size(); i++) {
            CallPolicy.IncomingTaskRule t = tasks.get(i);
            if (id.equals(t.id)) {
                String nextStatus = enabled ? "active" : "paused";
                tasks.set(i, new CallPolicy.IncomingTaskRule(
                        t.id, t.title, t.number, t.contactName, t.triggerMode,
                        t.instruction, t.opening, enabled, t.oneShot, nextStatus, t.createdAtMs));
                writeAll(tasks);
                return true;
            }
        }
        return false;
    }

    public synchronized void markCompleted(String id) {
        if (id == null || id.isEmpty()) return;
        List<CallPolicy.IncomingTaskRule> tasks = readAll();
        for (int i = 0; i < tasks.size(); i++) {
            CallPolicy.IncomingTaskRule t = tasks.get(i);
            if (id.equals(t.id)) {
                tasks.set(i, new CallPolicy.IncomingTaskRule(
                        t.id, t.title, t.number, t.contactName, t.triggerMode,
                        t.instruction, t.opening, false, t.oneShot, "completed", t.createdAtMs));
                writeAll(tasks);
                return;
            }
        }
    }

    public synchronized boolean remove(String id) {
        if (id == null) return false;
        List<CallPolicy.IncomingTaskRule> tasks = readAll();
        boolean removed = false;
        Iterator<CallPolicy.IncomingTaskRule> it = tasks.iterator();
        while (it.hasNext()) {
            if (id.equals(it.next().id)) {
                it.remove();
                removed = true;
            }
        }
        if (removed) writeAll(tasks);
        return removed;
    }

    public JSONArray toJson() throws Exception {
        JSONArray arr = new JSONArray();
        for (CallPolicy.IncomingTaskRule t : list()) arr.put(toJsonObject(t));
        return arr;
    }

    private static JSONObject toJsonObject(CallPolicy.IncomingTaskRule t) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", t.id);
        o.put("title", t.title);
        o.put("number", t.number);
        o.put("contact_name", t.contactName);
        o.put("trigger_mode", t.triggerMode);
        o.put("instruction", t.instruction);
        o.put("opening", t.opening);
        o.put("enabled", t.enabled);
        o.put("one_shot", t.oneShot);
        o.put("status", t.status);
        o.put("created_at_ms", t.createdAtMs);
        return o;
    }

    private static CallPolicy.IncomingTaskRule fromJsonObject(JSONObject o) {
        return new CallPolicy.IncomingTaskRule(
                o.optString("id"),
                o.optString("title"),
                o.optString("number"),
                o.optString("contact_name"),
                o.optString("trigger_mode", CallPolicy.IncomingTaskRule.TRIGGER_TIMEOUT),
                o.optString("instruction"),
                o.optString("opening"),
                o.optBoolean("enabled", true),
                o.optBoolean("one_shot", false),
                o.optString("status", "active"),
                o.optLong("created_at_ms", 0L));
    }

    private List<CallPolicy.IncomingTaskRule> readAll() {
        String raw = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TASKS, "[]");
        ArrayList<CallPolicy.IncomingTaskRule> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                out.add(fromJsonObject(arr.getJSONObject(i)));
            }
        } catch (Exception ignored) { }
        return out;
    }

    private void writeAll(List<CallPolicy.IncomingTaskRule> tasks) {
        try {
            JSONArray arr = new JSONArray();
            for (CallPolicy.IncomingTaskRule t : tasks) arr.put(toJsonObject(t));
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_TASKS, arr.toString()).apply();
        } catch (Exception ignored) { }
    }
}

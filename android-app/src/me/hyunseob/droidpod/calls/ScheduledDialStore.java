package me.hyunseob.droidpod.calls;

import android.content.Context;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Pending outbound dial tasks stored in SharedPreferences JSON. */
public final class ScheduledDialStore {
    private static final String PREFS = "droidpod_call_tasks";
    private static final String KEY_TASKS = "tasks";

    private final Context app;

    public ScheduledDialStore(Context ctx) {
        app = ctx.getApplicationContext();
    }

    public static final class Task {
        public final String id;
        public final String number;
        public final String name;
        public final String goal;
        public final String opening;
        public final long atMs;
        public final String status;
        /** 0=跟随全局默认卡，1=卡1，2=卡2。 */
        public final int simSlot;

        public Task(String id, String number, String name, String goal, String opening, long atMs, String status) {
            this(id, number, name, goal, opening, atMs, status, CallPolicy.SIM_SLOT_DEFAULT);
        }

        public Task(String id, String number, String name, String goal, String opening, long atMs, String status, int simSlot) {
            this.id = id;
            this.number = number;
            this.name = name;
            this.goal = goal;
            this.opening = opening;
            this.atMs = atMs;
            this.status = status;
            this.simSlot = CallPolicy.normalizeSimSlot(simSlot);
        }

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("number", number);
            o.put("name", name);
            o.put("goal", goal);
            o.put("opening", opening);
            o.put("at_ms", atMs);
            o.put("status", status);
            o.put("sim_slot", simSlot);
            return o;
        }

        static Task fromJson(JSONObject o) {
            return new Task(o.optString("id"), o.optString("number"), o.optString("name"),
                    o.optString("goal"), o.optString("opening"), o.optLong("at_ms"),
                    o.optString("status", "pending"), o.optInt("sim_slot", CallPolicy.SIM_SLOT_DEFAULT));
        }
    }

    public synchronized List<Task> list() {
        return new ArrayList<>(readAll());
    }

    public synchronized void add(Task task) {
        List<Task> tasks = readAll();
        tasks.add(task);
        writeAll(tasks);
    }

    public synchronized Task get(String id) {
        if (id == null) return null;
        for (Task t : readAll()) {
            if (id.equals(t.id)) return t;
        }
        return null;
    }

    public synchronized boolean update(Task updated) {
        if (updated == null || updated.id == null) return false;
        List<Task> tasks = readAll();
        for (int i = 0; i < tasks.size(); i++) {
            if (updated.id.equals(tasks.get(i).id)) {
                tasks.set(i, updated);
                writeAll(tasks);
                return true;
            }
        }
        return false;
    }

    public synchronized boolean remove(String id) {
        if (id == null) return false;
        List<Task> tasks = readAll();
        boolean removed = false;
        Iterator<Task> it = tasks.iterator();
        while (it.hasNext()) {
            if (id.equals(it.next().id)) {
                it.remove();
                removed = true;
            }
        }
        if (removed) writeAll(tasks);
        return removed;
    }

    public synchronized void updateStatus(String id, String status) {
        List<Task> tasks = readAll();
        for (int i = 0; i < tasks.size(); i++) {
            if (tasks.get(i).id.equals(id)) {
                Task t = tasks.get(i);
                tasks.set(i, new Task(t.id, t.number, t.name, t.goal, t.opening, t.atMs, status, t.simSlot));
                break;
            }
        }
        writeAll(tasks);
    }

    public synchronized void pruneBefore(long nowMs) {
        List<Task> tasks = readAll();
        Iterator<Task> it = tasks.iterator();
        while (it.hasNext()) {
            Task t = it.next();
            if (!"pending".equals(t.status) && t.atMs < nowMs - 86_400_000L) it.remove();
        }
        writeAll(tasks);
    }

    private List<Task> readAll() {
        String raw = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TASKS, "[]");
        ArrayList<Task> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                out.add(Task.fromJson(arr.getJSONObject(i)));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private void writeAll(List<Task> tasks) {
        try {
            JSONArray arr = new JSONArray();
            for (Task t : tasks) arr.put(t.toJson());
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_TASKS, arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    public JSONArray toJson() throws Exception {
        JSONArray arr = new JSONArray();
        for (Task t : list()) arr.put(t.toJson());
        return arr;
    }
}
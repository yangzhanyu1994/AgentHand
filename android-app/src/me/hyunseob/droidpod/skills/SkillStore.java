package me.hyunseob.droidpod.skills;

import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.Intent;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import me.hyunseob.droidpod.SensitiveApps;

/**
 * Android 私有 SQLite 技能记忆存储与机主授权管理（单方读写，不导出不备份）。
 * Go 侧通过内部本地 RPC（skill_lookup / skill_propose / skill_report）交互，不直接打开数据库文件。
 */
public final class SkillStore {
    private static final String TAG = "AgentHand-SkillStore";
    private static final String DB_NAME = "skill_memory.db";
    private static final int DB_VERSION = 1;

    private static final String META_GLOBAL_EPOCH = "global_epoch";
    private static final String META_AUTO_LEARN = "auto_learn_enabled";
    private static final String META_AUTO_REPLAY = "auto_replay_enabled";
    private static final String META_CROSS_CLIENT_SHARE = "cross_client_share_enabled";
    private static final String META_DEFAULT_ALLOW_ALL = "default_allow_non_sensitive";
    private static final String META_DEFAULT_ALLOW_CAPTURE = "default_allow_capture_pages";

    private static volatile SkillStore instance;

    private final Context appCtx;
    private final DbHelper helper;
    private final Object lock = new Object();
    private volatile boolean degraded = false;
    private volatile String degradedReason = "";

    public static SkillStore get(Context ctx) {
        if (instance == null) {
            synchronized (SkillStore.class) {
                if (instance == null) {
                    instance = new SkillStore(ctx.getApplicationContext());
                }
            }
        }
        return instance;
    }

    /** 仅供单元测试使用独立数据库名隔离测试数据。 */
    public static SkillStore openForTest(Context ctx, String dbName) {
        return new SkillStore(ctx.getApplicationContext(), dbName);
    }

    private SkillStore(Context ctx) {
        this(ctx, DB_NAME);
    }

    private SkillStore(Context ctx, String dbName) {
        this.appCtx = ctx;
        this.helper = new DbHelper(ctx, dbName);
    }

    public boolean isDegraded() {
        return degraded;
    }

    public String getDegradedReason() {
        return degradedReason;
    }

    /** 测试辅助：模拟数据库损坏或只读状态，不删除旧库。 */
    public void forceDegradedForTest(String reason) {
        this.degraded = true;
        this.degradedReason = reason == null ? "corrupt" : reason;
    }

    public void closeForTest() {
        synchronized (lock) {
            try {
                helper.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private SQLiteDatabase openDbWritable() {
        if (degraded) return null;
        try {
            return helper.getWritableDatabase();
        } catch (SQLiteException e) {
            degraded = true;
            degradedReason = e.getClass().getSimpleName();
            Log.e(TAG, "Skill DB unavailable (read/write failed, memory disabled safely): " + degradedReason);
            return null;
        }
    }

    // ---- 全局总开关与持久化代次（默认全关闭；清库自增 global_epoch 永不回退） ----

    public boolean isAutoLearnEnabled() {
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return false;
            return "1".equals(getMeta(db, META_AUTO_LEARN, "0"));
        }
    }

    public void setAutoLearnEnabled(boolean enabled) {
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return;
            putMeta(db, META_AUTO_LEARN, enabled ? "1" : "0");
            bumpGlobalEpoch(db);
        }
    }

    public boolean isAutoReplayEnabled() {
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return false;
            return "1".equals(getMeta(db, META_AUTO_REPLAY, "0"));
        }
    }

    public void setAutoReplayEnabled(boolean enabled) {
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return;
            putMeta(db, META_AUTO_REPLAY, enabled ? "1" : "0");
            bumpGlobalEpoch(db);
        }
    }

    public boolean isCrossClientShareEnabled() {
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return false;
            return "1".equals(getMeta(db, META_CROSS_CLIENT_SHARE, "0"));
        }
    }

    public void setCrossClientShareEnabled(boolean enabled) {
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return;
            putMeta(db, META_CROSS_CLIENT_SHARE, enabled ? "1" : "0");
            bumpGlobalEpoch(db);
        }
    }

    /** 是否开启「除敏感禁区外默认授权全部非敏感应用」（适用于全部已配对助手）。 */
    public boolean isDefaultAllowNonSensitiveEnabled() {
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return false;
            return "1".equals(getMeta(db, META_DEFAULT_ALLOW_ALL, "0"));
        }
    }

    public void setDefaultAllowNonSensitiveEnabled(boolean enabled) {
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return;
            putMeta(db, META_DEFAULT_ALLOW_ALL, enabled ? "1" : "0");
            bumpGlobalEpoch(db);
        }
    }

    /** 是否开启「默认允许非敏感应用回传目标页截图（orders_list / inbox_list）」。 */
    public boolean isDefaultAllowCaptureEnabled() {
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return false;
            return "1".equals(getMeta(db, META_DEFAULT_ALLOW_CAPTURE, "0"));
        }
    }

    public void setDefaultAllowCaptureEnabled(boolean enabled) {
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return;
            putMeta(db, META_DEFAULT_ALLOW_CAPTURE, enabled ? "1" : "0");
            bumpGlobalEpoch(db);
        }
    }

    public long getGlobalEpoch() {
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return 0L;
            return getGlobalEpochLocked(db);
        }
    }

    private long getGlobalEpochLocked(SQLiteDatabase db) {
        try {
            return Long.parseLong(getMeta(db, META_GLOBAL_EPOCH, "1"));
        } catch (NumberFormatException e) {
            return 1L;
        }
    }

    private long bumpGlobalEpoch(SQLiteDatabase db) {
        long next = getGlobalEpochLocked(db) + 1L;
        putMeta(db, META_GLOBAL_EPOCH, String.valueOf(next));
        return next;
    }

    private String getMeta(SQLiteDatabase db, String key, String defVal) {
        try (Cursor c = db.query("skill_meta", new String[]{"val"}, "k=?", new String[]{key}, null, null, null)) {
            if (c.moveToFirst()) return c.getString(0);
        } catch (SQLiteException e) {
            degraded = true;
            degradedReason = e.getClass().getSimpleName();
        }
        return defVal;
    }

    private void putMeta(SQLiteDatabase db, String key, String val) {
        ContentValues cv = new ContentValues();
        cv.put("k", key);
        cv.put("val", val);
        db.insertWithOnConflict("skill_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    // ---- 机主授权管理（与技能表分离，按 client_scope + app_package + display_mode） ----

    public long setGrant(String clientScope, String appPackage, String displayMode,
                         boolean learnEnabled, boolean replayEnabled, List<String> capturePages) {
        if (isBlank(clientScope) || isBlank(appPackage) || !SkillPolicy.isAllowedDisplayMode(displayMode)) {
            return -1L;
        }
        if (isPackageBlocked(appPackage)) {
            return -1L;
        }
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return -1L;
            long prevEpoch = 0L;
            try (Cursor c = db.query("skill_grant", new String[]{"epoch"},
                    "client_scope=? AND app_package=? AND display_mode=?",
                    new String[]{clientScope, appPackage, displayMode}, null, null, null)) {
                if (c.moveToFirst()) prevEpoch = c.getLong(0);
            }
            long nextEpoch = prevEpoch + 1L;
            JSONArray pagesArr = new JSONArray();
            if (capturePages != null) {
                Set<String> seen = new HashSet<>();
                for (String p : capturePages) {
                    if (SkillPolicy.isAllowedCapturePage(p) && seen.add(p)) {
                        pagesArr.put(p);
                    }
                }
            }
            ContentValues cv = new ContentValues();
            cv.put("client_scope", clientScope);
            cv.put("app_package", appPackage);
            cv.put("display_mode", displayMode);
            cv.put("learn_enabled", learnEnabled ? 1 : 0);
            cv.put("replay_enabled", replayEnabled ? 1 : 0);
            cv.put("capture_pages", pagesArr.toString());
            cv.put("epoch", nextEpoch);
            db.insertWithOnConflict("skill_grant", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            return nextEpoch;
        }
    }

    public boolean isAppBlocked(String pkg) {
        return isPackageBlocked(pkg);
    }

    public void deleteGrant(String clientScope, String appPackage, String displayMode) {
        if (isBlank(clientScope) || isBlank(appPackage) || isBlank(displayMode)) return;
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return;
            db.delete("skill_grant", "client_scope=? AND app_package=? AND display_mode=?",
                    new String[]{clientScope, appPackage, displayMode});
            db.delete("skill_share",
                    "(owner_client=? OR grantee_client=?) AND app_package=? AND display_mode=?",
                    new String[]{clientScope, clientScope, appPackage, displayMode});
        }
    }

    public JSONArray listGrants() {
        JSONArray out = new JSONArray();
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return out;
            try (Cursor c = db.query("skill_grant", null, null, null, null, null, "app_package ASC, client_scope ASC")) {
                while (c.moveToNext()) {
                    JSONObject obj = new JSONObject();
                    obj.put("client_scope", c.getString(c.getColumnIndexOrThrow("client_scope")));
                    obj.put("app_package", c.getString(c.getColumnIndexOrThrow("app_package")));
                    obj.put("display_mode", c.getString(c.getColumnIndexOrThrow("display_mode")));
                    obj.put("learn_enabled", c.getInt(c.getColumnIndexOrThrow("learn_enabled")) == 1);
                    obj.put("replay_enabled", c.getInt(c.getColumnIndexOrThrow("replay_enabled")) == 1);
                    obj.put("capture_pages", new JSONArray(c.getString(c.getColumnIndexOrThrow("capture_pages"))));
                    obj.put("epoch", c.getLong(c.getColumnIndexOrThrow("epoch")));
                    out.put(obj);
                }
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    // ---- 阶段 F：可选跨客户端限定版本只读借用（默认关闭） ----

    public String grantShare(String ownerClient, String granteeClient, String skillId) {
        if (isBlank(ownerClient) || isBlank(granteeClient) || ownerClient.equals(granteeClient) || isBlank(skillId)) {
            return "";
        }
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return "";
            try (Cursor c = db.query("skill",
                    new String[]{"client_scope", "app_package", "display_mode", "state", "active_revision", "epoch"},
                    "skill_id=?", new String[]{skillId}, null, null, null)) {
                if (!c.moveToFirst()) return "";
                String actualOwner = c.getString(0);
                String appPkg = c.getString(1);
                String displayMode = c.getString(2);
                String state = c.getString(3);
                int activeRev = c.getInt(4);
                long skillEpoch = c.getLong(5);
                if (!ownerClient.equals(actualOwner) || !SkillPolicy.STATE_ENABLED.equals(state) || activeRev <= 0) {
                    return "";
                }
                long ownerGrantEpoch = readGrantEpoch(db, ownerClient, appPkg, displayMode);
                long granteeGrantEpoch = readGrantEpoch(db, granteeClient, appPkg, displayMode);
                if (ownerGrantEpoch <= 0 || granteeGrantEpoch <= 0) {
                    return "";
                }
                String shareId = "sh_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                ContentValues cv = new ContentValues();
                cv.put("share_id", shareId);
                cv.put("owner_client", ownerClient);
                cv.put("grantee_client", granteeClient);
                cv.put("app_package", appPkg);
                cv.put("display_mode", displayMode);
                cv.put("skill_id", skillId);
                cv.put("pinned_revision", activeRev);
                cv.put("owner_epoch", ownerGrantEpoch);
                cv.put("grantee_epoch", granteeGrantEpoch);
                cv.put("skill_epoch", skillEpoch);
                cv.put("enabled", 1);
                cv.put("created_at", System.currentTimeMillis());
                db.insert("skill_share", null, cv);
                return shareId;
            } catch (Exception e) {
                return "";
            }
        }
    }

    public boolean revokeShare(String shareId) {
        if (isBlank(shareId)) return false;
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return false;
            ContentValues cv = new ContentValues();
            cv.put("enabled", 0);
            int rows = db.update("skill_share", cv, "share_id=?", new String[]{shareId});
            if (rows > 0) bumpGlobalEpoch(db);
            return rows > 0;
        }
    }

    public JSONArray listShares() {
        JSONArray out = new JSONArray();
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return out;
            try (Cursor c = db.query("skill_share", null, "enabled=1", null, null, null, "created_at DESC")) {
                while (c.moveToNext()) {
                    JSONObject obj = new JSONObject();
                    obj.put("share_id", c.getString(c.getColumnIndexOrThrow("share_id")));
                    obj.put("owner_client", c.getString(c.getColumnIndexOrThrow("owner_client")));
                    obj.put("grantee_client", c.getString(c.getColumnIndexOrThrow("grantee_client")));
                    obj.put("app_package", c.getString(c.getColumnIndexOrThrow("app_package")));
                    obj.put("display_mode", c.getString(c.getColumnIndexOrThrow("display_mode")));
                    obj.put("skill_id", c.getString(c.getColumnIndexOrThrow("skill_id")));
                    obj.put("pinned_revision", c.getInt(c.getColumnIndexOrThrow("pinned_revision")));
                    out.put(obj);
                }
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    // ---- 撤销客户端、删除与全量清空（过期 epoch 永不复活） ----

    public void revokeClient(String clientScope) {
        if (isBlank(clientScope)) return;
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return;
            db.beginTransaction();
            try {
                // 停用该客户端的所有授权并递增 epoch
                db.execSQL("UPDATE skill_grant SET learn_enabled=0, replay_enabled=0, capture_pages='[]', epoch=epoch+1 WHERE client_scope=?",
                        new Object[]{clientScope});
                // 停用该客户端作为授权方或接收方的全部借用
                db.execSQL("UPDATE skill_share SET enabled=0 WHERE owner_client=? OR grantee_client=?",
                        new Object[]{clientScope, clientScope});
                // 停用该客户端的所有技能并递增 epoch（重新配对不继承旧技能）
                db.execSQL("UPDATE skill SET state=?, epoch=epoch+1 WHERE client_scope=?",
                        new Object[]{SkillPolicy.STATE_DISABLED, clientScope});
                bumpGlobalEpoch(db);
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }
    }

    public void revokeAllClients() {
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return;
            db.beginTransaction();
            try {
                db.execSQL("UPDATE skill_grant SET learn_enabled=0, replay_enabled=0, capture_pages='[]', epoch=epoch+1");
                db.execSQL("UPDATE skill_share SET enabled=0");
                db.execSQL("UPDATE skill SET state=?, epoch=epoch+1", new Object[]{SkillPolicy.STATE_DISABLED});
                bumpGlobalEpoch(db);
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }
    }

    public boolean setSkillState(String skillId, String newState) {
        if (isBlank(skillId) || isBlank(newState)) return false;
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return false;
            db.beginTransaction();
            try {
                ContentValues cv = new ContentValues();
                cv.put("state", newState);
                int rows = db.update("skill", cv, "skill_id=?", new String[]{skillId});
                if (rows > 0) {
                    db.execSQL("UPDATE skill SET epoch=epoch+1 WHERE skill_id=?", new Object[]{skillId});
                    if (!SkillPolicy.STATE_ENABLED.equals(newState)) {
                        db.execSQL("UPDATE skill_share SET enabled=0 WHERE skill_id=?", new Object[]{skillId});
                    }
                    bumpGlobalEpoch(db);
                }
                db.setTransactionSuccessful();
                return rows > 0;
            } finally {
                db.endTransaction();
            }
        }
    }

    public boolean enableSkillByOwner(String skillId) {
        if (isBlank(skillId)) return false;
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return false;
            db.beginTransaction();
            try {
                int curActive = 0;
                int maxRev = 0;
                try (Cursor c = db.query("skill", new String[]{"active_revision"}, "skill_id=?", new String[]{skillId}, null, null, null)) {
                    if (!c.moveToFirst()) return false;
                    curActive = c.getInt(0);
                }
                try (Cursor rc = db.query("skill_revision", new String[]{"MAX(revision)"}, "skill_id=?", new String[]{skillId}, null, null, null)) {
                    if (rc.moveToFirst()) maxRev = rc.getInt(0);
                }
                int revToActivate = maxRev > 0 ? maxRev : curActive;
                if (revToActivate <= 0) return false;
                ContentValues cv = new ContentValues();
                cv.put("state", SkillPolicy.STATE_ENABLED);
                if (curActive > 0 && revToActivate != curActive) {
                    cv.put("prev_verified_revision", curActive);
                }
                cv.put("active_revision", revToActivate);
                cv.put("consecutive_failures", 0);
                cv.put("last_used_at", System.currentTimeMillis());
                db.update("skill", cv, "skill_id=?", new String[]{skillId});
                db.execSQL("UPDATE skill SET epoch=epoch+1 WHERE skill_id=?", new Object[]{skillId});
                bumpGlobalEpoch(db);
                db.setTransactionSuccessful();
                return true;
            } finally {
                db.endTransaction();
            }
        }
    }

    /** 回滚到上一个已验证版本；若无上一版本返回 false。 */
    public boolean rollbackSkill(String skillId) {
        if (isBlank(skillId)) return false;
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return false;
            db.beginTransaction();
            try {
                int activeRev = 0;
                int prevRev = 0;
                try (Cursor c = db.query("skill", new String[]{"active_revision", "prev_verified_revision"},
                        "skill_id=?", new String[]{skillId}, null, null, null)) {
                    if (!c.moveToFirst()) return false;
                    activeRev = c.getInt(0);
                    prevRev = c.getInt(1);
                }
                if (prevRev <= 0 || prevRev == activeRev) return false;
                ContentValues cv = new ContentValues();
                cv.put("active_revision", prevRev);
                cv.put("prev_verified_revision", 0);
                cv.put("state", SkillPolicy.STATE_ENABLED);
                cv.put("consecutive_failures", 0);
                db.update("skill", cv, "skill_id=?", new String[]{skillId});
                db.execSQL("UPDATE skill SET epoch=epoch+1 WHERE skill_id=?", new Object[]{skillId});
                // 升级/回滚后旧固定版本借用自动失效
                db.execSQL("UPDATE skill_share SET enabled=0 WHERE skill_id=?", new Object[]{skillId});
                bumpGlobalEpoch(db);
                db.setTransactionSuccessful();
                return true;
            } finally {
                db.endTransaction();
            }
        }
    }

    public boolean deleteSkill(String skillId) {
        if (isBlank(skillId)) return false;
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return false;
            db.beginTransaction();
            try {
                db.delete("skill_share", "skill_id=?", new String[]{skillId});
                db.delete("skill_run", "skill_id=?", new String[]{skillId});
                db.delete("skill_revision", "skill_id=?", new String[]{skillId});
                int rows = db.delete("skill", "skill_id=?", new String[]{skillId});
                if (rows > 0) bumpGlobalEpoch(db);
                db.setTransactionSuccessful();
                return rows > 0;
            } finally {
                db.endTransaction();
            }
        }
    }

    public int deleteByApp(String appPackage) {
        if (isBlank(appPackage)) return 0;
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return 0;
            db.beginTransaction();
            try {
                List<String> ids = querySkillIds(db, "app_package=?", new String[]{appPackage});
                for (String id : ids) {
                    db.delete("skill_share", "skill_id=?", new String[]{id});
                    db.delete("skill_run", "skill_id=?", new String[]{id});
                    db.delete("skill_revision", "skill_id=?", new String[]{id});
                    db.delete("skill", "skill_id=?", new String[]{id});
                }
                db.delete("skill_grant", "app_package=?", new String[]{appPackage});
                bumpGlobalEpoch(db);
                db.setTransactionSuccessful();
                return ids.size();
            } finally {
                db.endTransaction();
            }
        }
    }

    public int deleteByClient(String clientScope) {
        if (isBlank(clientScope)) return 0;
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return 0;
            db.beginTransaction();
            try {
                List<String> ids = querySkillIds(db, "client_scope=?", new String[]{clientScope});
                for (String id : ids) {
                    db.delete("skill_share", "skill_id=?", new String[]{id});
                    db.delete("skill_run", "skill_id=?", new String[]{id});
                    db.delete("skill_revision", "skill_id=?", new String[]{id});
                    db.delete("skill", "skill_id=?", new String[]{id});
                }
                db.delete("skill_share", "owner_client=? OR grantee_client=?", new String[]{clientScope, clientScope});
                db.delete("skill_grant", "client_scope=?", new String[]{clientScope});
                bumpGlobalEpoch(db);
                db.setTransactionSuccessful();
                return ids.size();
            } finally {
                db.endTransaction();
            }
        }
    }

    /** 全量清空技能、运行历史、授权与借用，保留且自增持久化 global_epoch（绝不回退旧值）。 */
    public long clearAll() {
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return 0L;
            db.beginTransaction();
            try {
                db.delete("skill_share", null, null);
                db.delete("skill_run", null, null);
                db.delete("skill_revision", null, null);
                db.delete("skill", null, null);
                db.delete("skill_grant", null, null);
                long nextEpoch = bumpGlobalEpoch(db);
                db.setTransactionSuccessful();
                return nextEpoch;
            } finally {
                db.endTransaction();
            }
        }
    }

    // ---- 人工教学保存与虚拟屏待验证候选派生 ----

    public JSONObject saveTeachingSkill(String clientScope, String appPackage, String displayMode,
                                        String intent, String pageKey, JSONObject templateObj,
                                        boolean deriveVirtualCandidate) {
        JSONObject out = new JSONObject();
        try {
            if (isBlank(clientScope) || isBlank(appPackage) || templateObj == null) {
                return out.put("ok", false).put("error_code", "invalid_args");
            }
            if (isPackageBlocked(appPackage)) {
                return out.put("ok", false).put("error_code", "protected_app");
            }
            String err = validateTemplateJsonObject(templateObj);
            if (!err.isEmpty()) {
                return out.put("ok", false).put("error_code", "invalid_template").put("error", err);
            }
            String appVer = resolveAppVersion(appPackage);
            String locale = currentLocaleTag();
            String templateJson = templateObj.toString();
            String digest = computeTemplateDigest(templateObj);

            synchronized (lock) {
                SQLiteDatabase db = openDbWritable();
                if (db == null) return out.put("ok", false).put("error_code", "storage_unavailable");
                if (countClientSkills(db, clientScope) >= SkillPolicy.MAX_SKILLS_PER_CLIENT) {
                    return out.put("ok", false).put("error_code", "quota_exceeded");
                }
                String skillId = insertSkillWithRevision(
                        db, clientScope, appPackage, displayMode, locale,
                        intent, pageKey == null ? "" : pageKey,
                        "teaching", SkillPolicy.STATE_CANDIDATE,
                        appVer, templateJson, digest);
                out.put("ok", true).put("skill_id", skillId);

                // 主屏教学保存后，若虚拟屏已授权该客户端和该应用，自动派生虚拟屏待验证候选（只复制脱敏步骤，不继承启用态/截图权/计数）
                if (deriveVirtualCandidate && SkillPolicy.DISPLAY_MAIN.equals(displayMode)) {
                    boolean virtualGranted = hasGrant(db, clientScope, appPackage, SkillPolicy.DISPLAY_VIRTUAL);
                    if (virtualGranted && countClientSkills(db, clientScope) < SkillPolicy.MAX_SKILLS_PER_CLIENT) {
                        JSONObject derived = new JSONObject(templateJson);
                        derived.put("display_mode", SkillPolicy.DISPLAY_VIRTUAL);
                        String derivedJson = derived.toString();
                        String derivedDigest = computeTemplateDigest(derived);
                        String derivedId = insertSkillWithRevision(
                                db, clientScope, appPackage, SkillPolicy.DISPLAY_VIRTUAL, locale,
                                intent, pageKey == null ? "" : pageKey,
                                "teaching_derived", SkillPolicy.STATE_PENDING_VERIFY,
                                appVer, derivedJson, derivedDigest);
                        out.put("derived_virtual_skill_id", derivedId);
                    } else {
                        out.put("virtual_grant_needed", true);
                    }
                }
                return out;
            }
        } catch (Exception e) {
            try {
                out.put("ok", false).put("error_code", "internal_error").put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
            return out;
        }
    }

    // ---- Go 内部 RPC 处理（不暴露给 MCP/脚本/批处理；caller_id 由 BridgeService 强制注入） ----

    public JSONObject rpcLookup(String callerId, JSONObject params) throws Exception {
        JSONObject out = new JSONObject();
        if (isBlank(callerId)) {
            return out.put("available", false).put("deny_reason", "revoked");
        }
        String appQuery = params != null ? params.optString("app", "").trim() : "";
        String displayMode = params != null ? params.optString("display_mode", SkillPolicy.DISPLAY_VIRTUAL).trim() : SkillPolicy.DISPLAY_VIRTUAL;
        String intent = params != null ? params.optString("intent", "").trim() : "";
        String pageKey = params != null ? params.optString("page_key", "").trim() : "";

        String pkg = resolvePackageName(appQuery);
        if (isBlank(pkg)) pkg = appQuery;
        if (isPackageBlocked(pkg)) {
            return out.put("available", false).put("deny_reason", "protected_app").put("app_package", pkg);
        }
        String appVer = resolveAppVersion(pkg);
        String locale = currentLocaleTag();

        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) {
                return out.put("available", false).put("unavailable_error", degradedReason);
            }
            boolean autoLearn = "1".equals(getMeta(db, META_AUTO_LEARN, "0"));
            boolean autoReplay = "1".equals(getMeta(db, META_AUTO_REPLAY, "0"));
            boolean shareOn = "1".equals(getMeta(db, META_CROSS_CLIENT_SHARE, "0"));
            long globalEpoch = getGlobalEpochLocked(db);

            EffectiveGrant eg = resolveEffectiveGrantLocked(db, callerId, pkg, displayMode, globalEpoch);
            boolean grantExists = eg.exists;
            boolean learnEnabled = eg.learnEnabled;
            boolean replayEnabled = eg.replayEnabled;
            long grantEpoch = eg.grantEpoch;
            JSONArray capturePages = eg.capturePages;

            boolean captureAllowed = grantExists && capturePages.length() > 0;
            // 若未开启任何开关且无回图授权，直接返回 available=false（兼容模式零额外行为）
            if (!grantExists && !autoLearn && !autoReplay) {
                return out.put("available", false)
                        .put("auto_learn", false)
                        .put("auto_replay", false)
                        .put("grant_epoch", 0L)
                        .put("global_epoch", globalEpoch)
                        .put("app_package", pkg);
            }

            out.put("available", true);
            out.put("auto_learn", autoLearn);
            out.put("auto_replay", autoReplay);
            out.put("learn_enabled", learnEnabled);
            out.put("replay_enabled", replayEnabled);
            out.put("capture_allowed", captureAllowed);
            out.put("capture_pages", capturePages);
            out.put("grant_epoch", grantEpoch);
            out.put("global_epoch", globalEpoch);
            out.put("app_package", pkg);
            out.put("app_version", appVer);
            out.put("locale", locale);

            JSONArray skillsArr = new JSONArray();
            JSONArray candsArr = new JSONArray();

            if (grantExists) {
                // 查询当前客户端的自有启用技能（最多 3 条）
                if (autoReplay && replayEnabled) {
                    loadSkillsForQuery(db, callerId, pkg, displayMode, intent, pageKey,
                            SkillPolicy.STATE_ENABLED, 3, false, "", skillsArr);
                }
                // 查询当前客户端待影子验证候选（最多 3 条）
                if (autoLearn && learnEnabled) {
                    loadCandidatesForQuery(db, callerId, pkg, displayMode, intent, pageKey, 3, candsArr);
                }
                // 阶段 F：仅当总开关开启、本客户端有控制复用授权、且无自有启用技能时，检查限定版本只读借用
                if (shareOn && autoReplay && replayEnabled && skillsArr.length() == 0) {
                    loadBorrowedSkills(db, callerId, pkg, displayMode, intent, pageKey, grantEpoch, 3, skillsArr);
                }
            }

            out.put("skills", skillsArr);
            out.put("candidates", candsArr);
            return out;
        }
    }

    public JSONObject rpcPropose(String callerId, JSONObject params) throws Exception {
        JSONObject out = new JSONObject();
        if (isBlank(callerId) || params == null) {
            return out.put("ok", false).put("error_code", "invalid_args");
        }
        String tplRaw = params.optString("template_json", "");
        String source = params.optString("source", "auto_learn");
        long reqGrantEpoch = params.optLong("grant_epoch", -1L);
        long reqGlobalEpoch = params.optLong("global_epoch", -1L);
        String appVersion = params.optString("app_version", "");

        if (!"auto_learn".equals(source)) {
            // 外部 RPC 只允许提交自主学习候选，不能伪造人工教学来源
            return out.put("ok", false).put("error_code", "invalid_args");
        }
        String rawErr = SkillPolicy.validateTemplateRawJson(tplRaw);
        if (!rawErr.isEmpty()) {
            return out.put("ok", false).put("error_code", "invalid_args").put("error", rawErr);
        }
        JSONObject tplObj = new JSONObject(tplRaw);
        String objErr = validateTemplateJsonObject(tplObj);
        if (!objErr.isEmpty()) {
            return out.put("ok", false).put("error_code", "invalid_args").put("error", objErr);
        }
        String pkg = tplObj.optString("app_package", "");
        String displayMode = tplObj.optString("display_mode", "");
        String intent = tplObj.optString("intent", "");
        String pageKey = tplObj.optString("page_key", "");
        String locale = tplObj.optString("locale", currentLocaleTag());
        if (isPackageBlocked(pkg)) {
            return out.put("ok", false).put("error_code", "protected_app");
        }
        String digest = computeTemplateDigest(tplObj);
        if (isBlank(appVersion)) appVersion = resolveAppVersion(pkg);

        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return out.put("ok", false).put("error_code", "storage_unavailable");
            if (!"1".equals(getMeta(db, META_AUTO_LEARN, "0"))) {
                return out.put("ok", false).put("error_code", "denied");
            }
            long curGlobalEpoch = getGlobalEpochLocked(db);
            if (reqGlobalEpoch > 0 && reqGlobalEpoch != curGlobalEpoch) {
                return out.put("ok", false).put("error_code", "epoch_mismatch");
            }
            long curGrantEpoch = readGrantEpochIfLearnAllowed(db, callerId, pkg, displayMode);
            if (curGrantEpoch <= 0 || (reqGrantEpoch > 0 && reqGrantEpoch != curGrantEpoch)) {
                return out.put("ok", false).put("error_code", "epoch_mismatch");
            }

            // 查找是否已有同范围技能：已启用且同版本绝不降级或谎报 candidate；跨版本仅新增备选修订且保留原启用态
            ExistingSkill existing = findExistingSkill(db, callerId, pkg, displayMode, intent, pageKey);
            if (existing != null && !isBlank(existing.skillId)) {
                if (SkillPolicy.STATE_ENABLED.equals(existing.state)) {
                    String activeVer = existing.activeRevision > 0
                            ? loadRevisionAppVersion(db, existing.skillId, existing.activeRevision)
                            : "";
                    boolean sameVersion = isBlank(appVersion) || isBlank(activeVer) || appVersion.equals(activeVer);
                    if (sameVersion) {
                        return out.put("ok", true)
                                .put("skill_id", existing.skillId)
                                .put("revision", existing.activeRevision > 0 ? existing.activeRevision : 1)
                                .put("state", SkillPolicy.STATE_ENABLED)
                                .put("shadow_matches", existing.shadowMatches)
                                .put("kept_enabled", true);
                    }
                    int nextRev = nextRevisionFor(db, existing.skillId);
                    insertRevision(db, existing.skillId, nextRev, appVersion, tplRaw, digest);
                    pruneRevisionsKeepActiveAndPrevAndLatest(db, existing.skillId, nextRev);
                    return out.put("ok", true)
                            .put("skill_id", existing.skillId)
                            .put("revision", nextRev)
                            .put("state", SkillPolicy.STATE_ENABLED)
                            .put("shadow_matches", existing.shadowMatches)
                            .put("kept_enabled", true);
                }
                int nextRev = nextRevisionFor(db, existing.skillId);
                insertRevision(db, existing.skillId, nextRev, appVersion, tplRaw, digest);
                pruneRevisionsKeepActiveAndPrevAndLatest(db, existing.skillId, nextRev);
                String nextState = existing.state;
                int nextShadow = existing.shadowMatches;
                if (SkillPolicy.STATE_NEEDS_RELEARN.equals(existing.state)) {
                    nextState = SkillPolicy.STATE_CANDIDATE;
                    nextShadow = 0;
                    ContentValues up = new ContentValues();
                    up.put("state", nextState);
                    up.put("shadow_matches", 0);
                    up.put("consecutive_failures", 0);
                    db.update("skill", up, "skill_id=?", new String[]{existing.skillId});
                }
                return out.put("ok", true)
                        .put("skill_id", existing.skillId)
                        .put("revision", nextRev)
                        .put("state", nextState)
                        .put("shadow_matches", nextShadow);
            }

            if (countClientSkills(db, callerId) >= SkillPolicy.MAX_SKILLS_PER_CLIENT) {
                return out.put("ok", false).put("error_code", "quota_exceeded");
            }
            String newId = insertSkillWithRevision(
                    db, callerId, pkg, displayMode, locale, intent, pageKey,
                    "auto_learn", SkillPolicy.STATE_CANDIDATE, appVersion, tplRaw, digest);
            return out.put("ok", true).put("skill_id", newId).put("revision", 1).put("state", SkillPolicy.STATE_CANDIDATE);
        }
    }

    public JSONObject rpcReport(String callerId, JSONObject params) throws Exception {
        JSONObject out = new JSONObject();
        if (isBlank(callerId) || params == null) {
            return out.put("ok", false).put("error_code", "invalid_args");
        }
        String skillId = params.optString("skill_id", "");
        int revision = params.optInt("revision", 0);
        long skillEpoch = params.optLong("epoch", -1L);
        long reqGrantEpoch = params.optLong("grant_epoch", -1L);
        long reqGlobalEpoch = params.optLong("global_epoch", -1L);
        String runId = params.optString("run_id", "");
        String resultCode = params.optString("result_code", "");
        int failedStep = params.optInt("failed_step", -1);
        long durationMs = Math.max(0L, params.optLong("duration_ms", 0L));
        int llmCalls = Math.max(0, params.optInt("llm_calls", 0));
        boolean borrowed = params.optBoolean("borrowed", false);
        String shareId = params.optString("share_id", "");

        if (isBlank(skillId) || revision <= 0 || isBlank(runId) || !SkillPolicy.isAllowedResultCode(resultCode)) {
            return out.put("ok", false).put("error_code", "invalid_args");
        }

        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return out.put("ok", false).put("error_code", "storage_unavailable");

            long curGlobalEpoch = getGlobalEpochLocked(db);
            if (reqGlobalEpoch > 0 && reqGlobalEpoch != curGlobalEpoch) {
                // 清库或总开关变更后的迟到回报直接失效，绝不重建记录
                return out.put("ok", false).put("error_code", "epoch_mismatch");
            }

            db.beginTransaction();
            try {
                // 查询目标技能；已删除技能直接返回 not_found 绝不重建
                String ownerClient;
                String appPkg;
                String displayMode;
                String source;
                String state;
                long curSkillEpoch;
                int shadowMatches;
                int consecFails;
                int activeRev;
                try (Cursor c = db.query("skill",
                        new String[]{"client_scope", "app_package", "display_mode", "source", "state",
                                "epoch", "shadow_matches", "consecutive_failures", "active_revision"},
                        "skill_id=?", new String[]{skillId}, null, null, null)) {
                    if (!c.moveToFirst()) {
                        return out.put("ok", false).put("error_code", "not_found");
                    }
                    ownerClient = c.getString(0);
                    appPkg = c.getString(1);
                    displayMode = c.getString(2);
                    source = c.getString(3);
                    state = c.getString(4);
                    curSkillEpoch = c.getLong(5);
                    shadowMatches = c.getInt(6);
                    consecFails = c.getInt(7);
                    activeRev = c.getInt(8);
                }

                if (skillEpoch > 0 && skillEpoch != curSkillEpoch) {
                    return out.put("ok", false).put("error_code", "epoch_mismatch");
                }
                long curGrantEpoch = readGrantEpoch(db, callerId, appPkg, displayMode);
                if (reqGrantEpoch > 0 && reqGrantEpoch != curGrantEpoch) {
                    return out.put("ok", false).put("error_code", "epoch_mismatch");
                }

                // 跨客户端借用隔离：接收方绝不能改来源客户端的训练计分；仅风险命中时允许隔离保护机主
                if (borrowed || !callerId.equals(ownerClient)) {
                    if (!isBlank(shareId) && "risk_blocked".equals(resultCode)) {
                        db.execSQL("UPDATE skill_share SET enabled=0 WHERE share_id=?", new Object[]{shareId});
                        db.execSQL("UPDATE skill SET state=?, epoch=epoch+1 WHERE skill_id=?",
                                new Object[]{SkillPolicy.STATE_QUARANTINED, skillId});
                        bumpGlobalEpoch(db);
                        db.setTransactionSuccessful();
                        return out.put("ok", true).put("state", SkillPolicy.STATE_QUARANTINED);
                    }
                    db.setTransactionSuccessful();
                    return out.put("ok", true).put("borrowed_isolated", true);
                }

                // 联合唯一键 (skill_id, revision, run_id) 防重试/断点续跑重复计分
                ContentValues runCv = new ContentValues();
                runCv.put("skill_id", skillId);
                runCv.put("revision", revision);
                runCv.put("run_id", runId);
                runCv.put("result_code", resultCode);
                runCv.put("failed_step", failedStep);
                runCv.put("duration_ms", durationMs);
                runCv.put("llm_calls", llmCalls);
                runCv.put("created_at", System.currentTimeMillis());
                long inserted = db.insertWithOnConflict("skill_run", null, runCv, SQLiteDatabase.CONFLICT_IGNORE);
                if (inserted == -1L) {
                    db.setTransactionSuccessful();
                    return out.put("ok", true).put("deduplicated", true).put("state", state);
                }

                if ("shadow_match".equals(resultCode)) {
                    shadowMatches++;
                    consecFails = 0;
                } else if ("success".equals(resultCode)) {
                    consecFails = 0;
                } else if (!SkillPolicy.NON_QUALITY_FAILURE_CODES.contains(resultCode)) {
                    consecFails++;
                }

                boolean autoReplay = "1".equals(getMeta(db, META_AUTO_REPLAY, "0"));
                String nextState = SkillPolicy.nextStateAfterRun(
                        state, source, shadowMatches, consecFails, resultCode, autoReplay);

                ContentValues up = new ContentValues();
                up.put("shadow_matches", shadowMatches);
                up.put("consecutive_failures", consecFails);
                up.put("state", nextState);
                if ("success".equals(resultCode) || "shadow_match".equals(resultCode)) {
                    up.put("last_used_at", System.currentTimeMillis());
                }
                if (SkillPolicy.STATE_ENABLED.equals(nextState) && activeRev != revision) {
                    if (activeRev > 0) up.put("prev_verified_revision", activeRev);
                    up.put("active_revision", revision);
                }
                db.update("skill", up, "skill_id=?", new String[]{skillId});
                if (SkillPolicy.STATE_QUARANTINED.equals(nextState) || SkillPolicy.STATE_NEEDS_RELEARN.equals(nextState)) {
                    db.execSQL("UPDATE skill_share SET enabled=0 WHERE skill_id=?", new Object[]{skillId});
                }

                pruneFailureRunsLocked(db, skillId);
                db.setTransactionSuccessful();
                return out.put("ok", true).put("state", nextState).put("shadow_matches", shadowMatches);
            } finally {
                db.endTransaction();
            }
        }
    }

    /**
     * 在实际执行点击/输入/读列表/截图动作前复核内部 _skill_meta 中的授权代次、撤销状态与回图权限。
     * 返回空字符串表示通过，否则返回错误码（revoked / denied / epoch_mismatch / display_mismatch）。
     */
    public String verifyActionMeta(String callerId, JSONObject meta, boolean isScreenshot) {
        if (meta == null) return "";
        if (isBlank(callerId)) return "revoked";
        long reqGlobalEpoch = meta.optLong("global_epoch", -1L);
        long reqGrantEpoch = meta.optLong("grant_epoch", -1L);
        String displayMode = meta.optString("display_mode", "");
        String pageKey = meta.optString("page_key", "");
        String skillId = meta.optString("skill_id", "");
        int revision = meta.optInt("revision", 0);
        long skillEpoch = meta.optLong("skill_epoch", -1L);
        boolean borrowed = meta.optBoolean("borrowed", false);
        String shareId = meta.optString("share_id", "");

        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return "revoked";
            long curGlobal = getGlobalEpochLocked(db);
            if (reqGlobalEpoch > 0 && reqGlobalEpoch != curGlobal) {
                return "revoked";
            }
            String appPkg = "";
            if (!isBlank(skillId)) {
                try (Cursor c = db.query("skill",
                        new String[]{"client_scope", "app_package", "display_mode", "state", "active_revision", "epoch"},
                        "skill_id=?", new String[]{skillId}, null, null, null)) {
                    if (!c.moveToFirst()) return "skill_revoked";
                    String owner = c.getString(0);
                    appPkg = c.getString(1);
                    String skillDm = c.getString(2);
                    String st = c.getString(3);
                    int activeRev = c.getInt(4);
                    long curEpoch = c.getLong(5);
                    if (!SkillPolicy.STATE_ENABLED.equals(st) || (revision > 0 && activeRev != revision)
                            || (skillEpoch > 0 && curEpoch != skillEpoch)) {
                        return "skill_revoked";
                    }
                    if (!isBlank(displayMode) && !displayMode.equals(skillDm)) {
                        return "display_mismatch";
                    }
                    if (borrowed || !callerId.equals(owner)) {
                        if (!"1".equals(getMeta(db, META_CROSS_CLIENT_SHARE, "0")) || isBlank(shareId)) {
                            return "denied";
                        }
                        if (!isShareValidLocked(db, shareId, owner, callerId, skillId, activeRev, curEpoch)) {
                            return "revoked";
                        }
                    }
                }
            }
            if (!isBlank(appPkg)) {
                if (isPackageBlocked(appPkg)) return "protected";
                EffectiveGrant eg = resolveEffectiveGrantLocked(db, callerId, appPkg, displayMode, curGlobal);
                if (!eg.exists) return "denied";
                if (reqGrantEpoch > 0 && reqGrantEpoch != eg.grantEpoch) {
                    return "revoked";
                }
                if (isScreenshot) {
                    if (!containsJsonString(eg.capturePages.toString(), pageKey)) return "denied";
                } else if (!eg.replayEnabled || !"1".equals(getMeta(db, META_AUTO_REPLAY, "0"))) {
                    return "denied";
                }
            } else if (isScreenshot && !isBlank(pageKey)) {
                // 直接当前页截图（无 skill_id）：优先放行已开启默认非敏感应用回图，否则按显式授权校验
                boolean ok = "1".equals(getMeta(db, META_DEFAULT_ALLOW_ALL, "0"))
                        && "1".equals(getMeta(db, META_DEFAULT_ALLOW_CAPTURE, "0"))
                        && SkillPolicy.isAllowedCapturePage(pageKey)
                        && (reqGrantEpoch <= 0 || reqGrantEpoch == curGlobal);
                if (!ok) {
                    try (Cursor gc = db.query("skill_grant",
                            new String[]{"capture_pages", "epoch"},
                            "client_scope=? AND display_mode=?",
                            new String[]{callerId, displayMode}, null, null, null)) {
                        while (gc.moveToNext()) {
                            if (containsJsonString(gc.getString(0), pageKey)
                                    && (reqGrantEpoch <= 0 || gc.getLong(1) == reqGrantEpoch)) {
                                ok = true;
                                break;
                            }
                        }
                    }
                }
                if (!ok) return "denied";
            }
            return "";
        }
    }

    // ---- 管理页只读聚合指标与技能详情查询 ----

    public JSONObject getOverviewStats() {
        JSONObject out = new JSONObject();
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return out;
            try {
                out.put("auto_learn", "1".equals(getMeta(db, META_AUTO_LEARN, "0")));
                out.put("auto_replay", "1".equals(getMeta(db, META_AUTO_REPLAY, "0")));
                out.put("cross_client_share", "1".equals(getMeta(db, META_CROSS_CLIENT_SHARE, "0")));
                out.put("default_allow_all", "1".equals(getMeta(db, META_DEFAULT_ALLOW_ALL, "0")));
                out.put("default_allow_capture", "1".equals(getMeta(db, META_DEFAULT_ALLOW_CAPTURE, "0")));
                out.put("enabled_count", scalarInt(db, "SELECT COUNT(*) FROM skill WHERE state=?", new String[]{SkillPolicy.STATE_ENABLED}));
                out.put("total_count", scalarInt(db, "SELECT COUNT(*) FROM skill", null));
                out.put("grant_count", scalarInt(db, "SELECT COUNT(*) FROM skill_grant", null));
                long dayStart = System.currentTimeMillis() - 24L * 60L * 60L * 1000L;
                out.put("today_success_count", scalarInt(db,
                        "SELECT COUNT(*) FROM skill_run WHERE result_code='success' AND created_at>=?",
                        new String[]{String.valueOf(dayStart)}));
                out.put("today_fallback_count", scalarInt(db,
                        "SELECT COUNT(*) FROM skill_run WHERE result_code IN ('fallback','ambiguous_target','structure_mismatch','version_changed') AND created_at>=?",
                        new String[]{String.valueOf(dayStart)}));
                long recentMs = scalarLong(db,
                        "SELECT duration_ms FROM skill_run ORDER BY created_at DESC LIMIT 1", null);
                out.put("recent_duration_ms", recentMs);
                out.put("global_epoch", getGlobalEpochLocked(db));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    public JSONArray listSkills() {
        JSONArray out = new JSONArray();
        synchronized (lock) {
            SQLiteDatabase db = openDbWritable();
            if (db == null) return out;
            try (Cursor c = db.query("skill", null, null, null, null, null, "app_package ASC, display_mode ASC, created_at DESC")) {
                while (c.moveToNext()) {
                    String skillId = c.getString(c.getColumnIndexOrThrow("skill_id"));
                    int activeRev = c.getInt(c.getColumnIndexOrThrow("active_revision"));
                    int prevRev = c.getInt(c.getColumnIndexOrThrow("prev_verified_revision"));
                    JSONObject item = new JSONObject();
                    item.put("skill_id", skillId);
                    item.put("client_scope", c.getString(c.getColumnIndexOrThrow("client_scope")));
                    item.put("app_package", c.getString(c.getColumnIndexOrThrow("app_package")));
                    item.put("display_mode", c.getString(c.getColumnIndexOrThrow("display_mode")));
                    item.put("locale", c.getString(c.getColumnIndexOrThrow("locale")));
                    item.put("intent", c.getString(c.getColumnIndexOrThrow("intent")));
                    item.put("page_key", c.getString(c.getColumnIndexOrThrow("page_key")));
                    item.put("source", c.getString(c.getColumnIndexOrThrow("source")));
                    item.put("state", c.getString(c.getColumnIndexOrThrow("state")));
                    item.put("active_revision", activeRev);
                    item.put("can_rollback", prevRev > 0 && prevRev != activeRev);
                    item.put("shadow_matches", c.getInt(c.getColumnIndexOrThrow("shadow_matches")));
                    item.put("last_used_at", c.getLong(c.getColumnIndexOrThrow("last_used_at")));
                    // 最近 20 次有效复用统计（绝不把 1 次成功显示为 100%）
                    int[] recent = recent20SuccessAndTotal(db, skillId);
                    item.put("recent_success", recent[0]);
                    item.put("recent_total", recent[1]);
                    // 附带最新脱敏模板与最近失败枚举
                    JSONObject revInfo = loadLatestRevision(db, skillId, activeRev);
                    if (revInfo != null) {
                        item.put("app_version", revInfo.optString("app_version", ""));
                        item.put("template_json", revInfo.optString("template_json", "{}"));
                    }
                    item.put("recent_failures", listRecentFailureCodes(db, skillId, 5));
                    out.put(item);
                }
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    // ---- 内部辅助 ----

    private boolean isPackageBlocked(String pkg) {
        return SkillPolicy.isForbiddenPackage(pkg) || SensitiveApps.isSensitive(pkg);
    }

    private String validateTemplateJsonObject(JSONObject tpl) {
        if (tpl.optInt("schema_version", -1) != SkillPolicy.SCHEMA_VERSION) {
            return "invalid schema_version";
        }
        String intent = tpl.optString("intent", "");
        if (!SkillPolicy.isAllowedIntent(intent)) return "invalid intent";
        String pkg = tpl.optString("app_package", "");
        if (isPackageBlocked(pkg)) return "forbidden app_package";
        String dm = tpl.optString("display_mode", "");
        if (!SkillPolicy.isAllowedDisplayMode(dm)) return "invalid display_mode";
        JSONArray steps = tpl.optJSONArray("steps");
        if (steps == null || (steps.length() == 0 && !SkillPolicy.INTENT_NAV_CAPTURE.equals(intent))) {
            return "steps required";
        }
        if (steps.length() > SkillPolicy.MAX_STEPS) return "too many steps";
        int captureCount = 0;
        for (int i = 0; i < steps.length(); i++) {
            JSONObject st = steps.optJSONObject(i);
            if (st == null) return "invalid step object";
            String op = st.optString("op", "");
            if (!SkillPolicy.isAllowedOp(op)) return "forbidden op: " + op;
            if ("capture_current_view".equals(op)) {
                captureCount++;
                if (!SkillPolicy.INTENT_NAV_CAPTURE.equals(intent) || i != steps.length() - 1) {
                    return "capture_current_view must be final step of navigate_and_capture";
                }
            }
            JSONObject target = st.optJSONObject("target");
            if (target != null) {
                String tErr = validateTargetObj(target);
                if (!tErr.isEmpty()) return tErr;
            }
            String vf = st.optString("value_from", "");
            if (!vf.isEmpty() && !"keyword".equals(vf)) return "invalid value_from";
            String lf = st.optString("limit_from", "");
            if (!lf.isEmpty() && !"limit".equals(lf)) return "invalid limit_from";
        }
        if (SkillPolicy.INTENT_NAV_CAPTURE.equals(intent) && captureCount != 1) {
            return "navigate_and_capture needs exactly 1 capture_current_view";
        }
        JSONArray anchors = tpl.optJSONArray("anchors");
        if (anchors != null) {
            for (int i = 0; i < anchors.length(); i++) {
                JSONObject a = anchors.optJSONObject(i);
                if (a == null) return "invalid anchor";
                String aErr = validateTargetObj(a);
                if (!aErr.isEmpty()) return aErr;
            }
        }
        return checkNoForbiddenKeysRecursive(tpl);
    }

    private String validateTargetObj(JSONObject t) {
        String role = t.optString("role", "");
        if (!SkillPolicy.isAllowedRole(role)) return "invalid role: " + role;
        String parentRole = t.optString("parent_role", "");
        if (!parentRole.isEmpty() && !SkillPolicy.isAllowedRole(parentRole)) return "invalid parent_role";
        String resId = t.optString("res_id", "");
        if (!resId.isEmpty() && SkillPolicy.sanitizeResId(resId).isEmpty()) return "unstable res_id";
        String parentResId = t.optString("parent_res_id", "");
        if (!parentResId.isEmpty() && SkillPolicy.sanitizeResId(parentResId).isEmpty()) return "unstable parent_res_id";
        String navSlot = t.optString("nav_slot", "");
        if (!navSlot.isEmpty() && !SkillPolicy.isAllowedNavSlot(navSlot)) return "invalid nav_slot: " + navSlot;
        return "";
    }

    private String checkNoForbiddenKeysRecursive(Object node) {
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            Iterator<String> it = obj.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (SkillPolicy.FORBIDDEN_TEMPLATE_KEYS.contains(k.toLowerCase(Locale.ROOT))) {
                    return "forbidden key: " + k;
                }
                String err = checkNoForbiddenKeysRecursive(obj.opt(k));
                if (!err.isEmpty()) return err;
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                String err = checkNoForbiddenKeysRecursive(arr.opt(i));
                if (!err.isEmpty()) return err;
            }
        }
        return "";
    }

    private String computeTemplateDigest(JSONObject tpl) {
        StringBuilder sb = new StringBuilder();
        sb.append("v=").append(tpl.optInt("schema_version", 1))
                .append("|i=").append(tpl.optString("intent", ""))
                .append("|p=").append(tpl.optString("app_package", ""))
                .append("|d=").append(tpl.optString("display_mode", ""))
                .append("|k=").append(tpl.optString("page_key", ""));
        JSONArray anchors = tpl.optJSONArray("anchors");
        if (anchors != null) {
            for (int i = 0; i < anchors.length(); i++) {
                JSONObject a = anchors.optJSONObject(i);
                if (a != null) {
                    sb.append("\na:").append(a.optString("role", "")).append(":")
                            .append(SkillPolicy.sanitizeResId(a.optString("res_id", "")))
                            .append(":").append(a.optString("parent_role", ""))
                            .append(":").append(SkillPolicy.sanitizeResId(a.optString("parent_res_id", "")));
                }
            }
        }
        JSONArray steps = tpl.optJSONArray("steps");
        if (steps != null) {
            for (int i = 0; i < steps.length(); i++) {
                JSONObject s = steps.optJSONObject(i);
                if (s == null) continue;
                sb.append("\ns:").append(s.optString("op", "")).append(":")
                        .append(s.optString("when", "")).append(":")
                        .append(s.optString("value_from", "")).append(":")
                        .append(s.optString("limit_from", "")).append(":")
                        .append(s.optString("expect", ""));
                JSONObject t = s.optJSONObject("target");
                if (t != null) {
                    List<String> sibs = new ArrayList<>();
                    JSONArray sa = t.optJSONArray("sibling_roles");
                    if (sa != null) {
                        for (int j = 0; j < sa.length(); j++) sibs.add(sa.optString(j, ""));
                    }
                    Collections.sort(sibs);
                    sb.append(":").append(t.optString("role", ""))
                            .append(":").append(SkillPolicy.sanitizeResId(t.optString("res_id", "")))
                            .append(":").append(t.optString("parent_role", ""))
                            .append(":").append(SkillPolicy.sanitizeResId(t.optString("parent_res_id", "")))
                            .append(":").append(String.join(",", sibs))
                            .append(":").append(t.optBoolean("editable", false))
                            .append(":").append(t.optString("nav_slot", ""));
                }
            }
        }
        return SkillPolicy.sha256Prefix16(sb.toString());
    }

    private String insertSkillWithRevision(SQLiteDatabase db, String clientScope, String pkg, String displayMode,
                                           String locale, String intent, String pageKey, String source, String state,
                                           String appVersion, String templateJson, String digest) {
        String skillId = "sk_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        long now = System.currentTimeMillis();
        ContentValues sv = new ContentValues();
        sv.put("skill_id", skillId);
        sv.put("client_scope", clientScope);
        sv.put("app_package", pkg);
        sv.put("display_mode", displayMode);
        sv.put("locale", locale == null ? "" : locale);
        sv.put("intent", intent);
        sv.put("page_key", pageKey == null ? "" : pageKey);
        sv.put("source", source);
        sv.put("state", state);
        sv.put("active_revision", SkillPolicy.STATE_ENABLED.equals(state) ? 1 : 0);
        sv.put("prev_verified_revision", 0);
        sv.put("epoch", 1L);
        sv.put("shadow_matches", 0);
        sv.put("consecutive_failures", 0);
        sv.put("created_at", now);
        sv.put("last_used_at", 0L);
        db.insert("skill", null, sv);
        insertRevision(db, skillId, 1, appVersion, templateJson, digest);
        return skillId;
    }

    private void insertRevision(SQLiteDatabase db, String skillId, int rev, String appVersion,
                                String templateJson, String digest) {
        ContentValues rv = new ContentValues();
        rv.put("skill_id", skillId);
        rv.put("revision", rev);
        rv.put("schema_version", SkillPolicy.SCHEMA_VERSION);
        rv.put("app_version", appVersion == null ? "" : appVersion);
        rv.put("template_json", templateJson);
        rv.put("structure_digest", digest == null ? "" : digest);
        rv.put("created_at", System.currentTimeMillis());
        db.insertWithOnConflict("skill_revision", null, rv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    private void pruneRevisionsKeepActiveAndPrevAndLatest(SQLiteDatabase db, String skillId, int latestRev) {
        int activeRev = 0;
        int prevRev = 0;
        try (Cursor c = db.query("skill", new String[]{"active_revision", "prev_verified_revision"},
                "skill_id=?", new String[]{skillId}, null, null, null)) {
            if (c.moveToFirst()) {
                activeRev = c.getInt(0);
                prevRev = c.getInt(1);
            }
        }
        db.execSQL("DELETE FROM skill_revision WHERE skill_id=? AND revision NOT IN (?,?,?)",
                new Object[]{skillId, activeRev, prevRev, latestRev});
    }

    private void pruneFailureRunsLocked(SQLiteDatabase db, String skillId) {
        long cutoff = System.currentTimeMillis() - SkillPolicy.FAILURE_RETENTION_MS;
        db.delete("skill_run", "skill_id=? AND result_code NOT IN ('success','shadow_match') AND created_at<?",
                new String[]{skillId, String.valueOf(cutoff)});
        db.execSQL("DELETE FROM skill_run WHERE skill_id=? AND result_code NOT IN ('success','shadow_match') "
                        + "AND rowid NOT IN (SELECT rowid FROM skill_run WHERE skill_id=? AND result_code NOT IN ('success','shadow_match') "
                        + "ORDER BY created_at DESC LIMIT ?)",
                new Object[]{skillId, skillId, SkillPolicy.MAX_FAILURE_RECORDS_PER_SKILL});
    }

    private void loadSkillsForQuery(SQLiteDatabase db, String clientScope, String pkg, String displayMode,
                                    String intent, String pageKey, String state, int limit,
                                    boolean borrowed, String shareId, JSONArray dest) throws Exception {
        StringBuilder sel = new StringBuilder("client_scope=? AND app_package=? AND display_mode=? AND state=?");
        List<String> args = new ArrayList<>();
        args.add(clientScope);
        args.add(pkg);
        args.add(displayMode);
        args.add(state);
        if (!isBlank(intent)) {
            if (SkillPolicy.INTENT_NAV_CAPTURE.equals(intent)) {
                // navigate_and_capture 可复用同页面已验证的 open_readonly_page 导航路线（截图权限仍严格单独校验）
                sel.append(" AND intent IN (?,?)");
                args.add(SkillPolicy.INTENT_NAV_CAPTURE);
                args.add(SkillPolicy.INTENT_OPEN_READONLY);
            } else {
                sel.append(" AND intent=?");
                args.add(intent);
            }
        }
        if (!isBlank(pageKey)) {
            sel.append(" AND (page_key=? OR page_key='')");
            args.add(pageKey);
        }
        try (Cursor c = db.query("skill", null, sel.toString(), args.toArray(new String[0]),
                null, null, "last_used_at DESC, created_at DESC", String.valueOf(limit))) {
            while (c.moveToNext()) {
                String skillId = c.getString(c.getColumnIndexOrThrow("skill_id"));
                int rev = c.getInt(c.getColumnIndexOrThrow("active_revision"));
                if (rev <= 0) continue;
                JSONObject revObj = loadRevision(db, skillId, rev);
                if (revObj == null) continue;
                dest.put(buildSkillRecordJson(c, revObj, borrowed, shareId));
            }
        }
    }

    private void loadCandidatesForQuery(SQLiteDatabase db, String clientScope, String pkg, String displayMode,
                                        String intent, String pageKey, int limit, JSONArray dest) throws Exception {
        StringBuilder sel = new StringBuilder("client_scope=? AND app_package=? AND display_mode=? AND state IN (?,?)");
        List<String> args = new ArrayList<>();
        args.add(clientScope);
        args.add(pkg);
        args.add(displayMode);
        args.add(SkillPolicy.STATE_CANDIDATE);
        args.add(SkillPolicy.STATE_PENDING_VERIFY);
        if (!isBlank(intent)) {
            if (SkillPolicy.INTENT_NAV_CAPTURE.equals(intent)) {
                // navigate_and_capture 可复用同页面已验证的 open_readonly_page 导航路线（截图权限仍严格单独校验）
                sel.append(" AND intent IN (?,?)");
                args.add(SkillPolicy.INTENT_NAV_CAPTURE);
                args.add(SkillPolicy.INTENT_OPEN_READONLY);
            } else {
                sel.append(" AND intent=?");
                args.add(intent);
            }
        }
        if (!isBlank(pageKey)) {
            sel.append(" AND (page_key=? OR page_key='')");
            args.add(pageKey);
        }
        try (Cursor c = db.query("skill", null, sel.toString(), args.toArray(new String[0]),
                null, null, "created_at DESC", String.valueOf(limit))) {
            while (c.moveToNext()) {
                String skillId = c.getString(c.getColumnIndexOrThrow("skill_id"));
                JSONObject revObj = loadLatestRevision(db, skillId, 0);
                if (revObj == null) continue;
                dest.put(buildSkillRecordJson(c, revObj, false, ""));
            }
        }
    }

    private void loadBorrowedSkills(SQLiteDatabase db, String granteeClient, String pkg, String displayMode,
                                    String intent, String pageKey, long granteeGrantEpoch, int limit, JSONArray dest) throws Exception {
        try (Cursor sc = db.query("skill_share", null,
                "grantee_client=? AND app_package=? AND display_mode=? AND enabled=1",
                new String[]{granteeClient, pkg, displayMode}, null, null, "created_at DESC", String.valueOf(limit))) {
            while (sc.moveToNext()) {
                String shareId = sc.getString(sc.getColumnIndexOrThrow("share_id"));
                String ownerClient = sc.getString(sc.getColumnIndexOrThrow("owner_client"));
                String skillId = sc.getString(sc.getColumnIndexOrThrow("skill_id"));
                int pinnedRev = sc.getInt(sc.getColumnIndexOrThrow("pinned_revision"));
                long ownerEpoch = sc.getLong(sc.getColumnIndexOrThrow("owner_epoch"));
                long savedGranteeEpoch = sc.getLong(sc.getColumnIndexOrThrow("grantee_epoch"));
                long savedSkillEpoch = sc.getLong(sc.getColumnIndexOrThrow("skill_epoch"));

                if (savedGranteeEpoch != granteeGrantEpoch) continue;
                long curOwnerGrantEpoch = readGrantEpoch(db, ownerClient, pkg, displayMode);
                if (curOwnerGrantEpoch != ownerEpoch) continue;

                try (Cursor c = db.query("skill", null, "skill_id=?", new String[]{skillId}, null, null, null)) {
                    if (!c.moveToFirst()) continue;
                    if (!SkillPolicy.STATE_ENABLED.equals(c.getString(c.getColumnIndexOrThrow("state")))) continue;
                    if (c.getInt(c.getColumnIndexOrThrow("active_revision")) != pinnedRev) continue;
                    if (c.getLong(c.getColumnIndexOrThrow("epoch")) != savedSkillEpoch) continue;
                    if (!isBlank(intent) && !intent.equals(c.getString(c.getColumnIndexOrThrow("intent")))) continue;
                    String spk = c.getString(c.getColumnIndexOrThrow("page_key"));
                    if (!isBlank(pageKey) && !isBlank(spk) && !pageKey.equals(spk)) continue;
                    JSONObject revObj = loadRevision(db, skillId, pinnedRev);
                    if (revObj == null) continue;
                    dest.put(buildSkillRecordJson(c, revObj, true, shareId));
                }
            }
        }
    }

    private boolean isShareValidLocked(SQLiteDatabase db, String shareId, String ownerClient,
                                       String granteeClient, String skillId, int activeRev, long curSkillEpoch) {
        try (Cursor sc = db.query("skill_share", null, "share_id=? AND enabled=1", new String[]{shareId}, null, null, null)) {
            if (!sc.moveToFirst()) return false;
            if (!ownerClient.equals(sc.getString(sc.getColumnIndexOrThrow("owner_client")))) return false;
            if (!granteeClient.equals(sc.getString(sc.getColumnIndexOrThrow("grantee_client")))) return false;
            if (!skillId.equals(sc.getString(sc.getColumnIndexOrThrow("skill_id")))) return false;
            if (sc.getInt(sc.getColumnIndexOrThrow("pinned_revision")) != activeRev) return false;
            if (sc.getLong(sc.getColumnIndexOrThrow("skill_epoch")) != curSkillEpoch) return false;
            String pkg = sc.getString(sc.getColumnIndexOrThrow("app_package"));
            String dm = sc.getString(sc.getColumnIndexOrThrow("display_mode"));
            if (readGrantEpoch(db, ownerClient, pkg, dm) != sc.getLong(sc.getColumnIndexOrThrow("owner_epoch"))) return false;
            if (readGrantEpoch(db, granteeClient, pkg, dm) != sc.getLong(sc.getColumnIndexOrThrow("grantee_epoch"))) return false;
            return true;
        }
    }

    private JSONObject buildSkillRecordJson(Cursor skillCur, JSONObject revObj, boolean borrowed, String shareId) throws Exception {
        JSONObject rec = new JSONObject();
        rec.put("skill_id", skillCur.getString(skillCur.getColumnIndexOrThrow("skill_id")));
        rec.put("revision", revObj.getInt("revision"));
        rec.put("state", skillCur.getString(skillCur.getColumnIndexOrThrow("state")));
        rec.put("source", skillCur.getString(skillCur.getColumnIndexOrThrow("source")));
        rec.put("app_package", skillCur.getString(skillCur.getColumnIndexOrThrow("app_package")));
        rec.put("app_version", revObj.optString("app_version", ""));
        rec.put("display_mode", skillCur.getString(skillCur.getColumnIndexOrThrow("display_mode")));
        rec.put("locale", skillCur.getString(skillCur.getColumnIndexOrThrow("locale")));
        rec.put("intent", skillCur.getString(skillCur.getColumnIndexOrThrow("intent")));
        rec.put("page_key", skillCur.getString(skillCur.getColumnIndexOrThrow("page_key")));
        rec.put("epoch", skillCur.getLong(skillCur.getColumnIndexOrThrow("epoch")));
        rec.put("shadow_matches", skillCur.getInt(skillCur.getColumnIndexOrThrow("shadow_matches")));
        rec.put("structure_digest", revObj.optString("structure_digest", ""));
        rec.put("template", new JSONObject(revObj.getString("template_json")));
        if (borrowed) {
            rec.put("borrowed", true);
            rec.put("share_id", shareId);
        }
        return rec;
    }

    private JSONObject loadRevision(SQLiteDatabase db, String skillId, int rev) throws Exception {
        try (Cursor c = db.query("skill_revision", null, "skill_id=? AND revision=?",
                new String[]{skillId, String.valueOf(rev)}, null, null, null)) {
            if (!c.moveToFirst()) return null;
            return cursorToRevision(c);
        }
    }

    private JSONObject loadLatestRevision(SQLiteDatabase db, String skillId, int preferredRev) throws Exception {
        if (preferredRev > 0) {
            JSONObject r = loadRevision(db, skillId, preferredRev);
            if (r != null) return r;
        }
        try (Cursor c = db.query("skill_revision", null, "skill_id=?",
                new String[]{skillId}, null, null, "revision DESC", "1")) {
            if (!c.moveToFirst()) return null;
            return cursorToRevision(c);
        }
    }

    private JSONObject cursorToRevision(Cursor c) throws Exception {
        JSONObject obj = new JSONObject();
        obj.put("revision", c.getInt(c.getColumnIndexOrThrow("revision")));
        obj.put("app_version", c.getString(c.getColumnIndexOrThrow("app_version")));
        obj.put("template_json", c.getString(c.getColumnIndexOrThrow("template_json")));
        obj.put("structure_digest", c.getString(c.getColumnIndexOrThrow("structure_digest")));
        return obj;
    }

    private static final class EffectiveGrant {
        final boolean exists;
        final boolean learnEnabled;
        final boolean replayEnabled;
        final long grantEpoch;
        final JSONArray capturePages;

        EffectiveGrant(boolean exists, boolean learnEnabled, boolean replayEnabled, long grantEpoch, JSONArray capturePages) {
            this.exists = exists;
            this.learnEnabled = learnEnabled;
            this.replayEnabled = replayEnabled;
            this.grantEpoch = grantEpoch;
            this.capturePages = capturePages != null ? capturePages : new JSONArray();
        }
    }

    /**
     * 统一结算当前客户端在目标应用与屏幕上的有效授权：
     * 敏感/禁区应用永远拒绝；有显式单应用配置时优先使用；否则在开启「默认授权非敏感应用」后自动放行。
     */
    private EffectiveGrant resolveEffectiveGrantLocked(SQLiteDatabase db, String clientScope, String pkg,
                                                       String displayMode, long globalEpoch) {
        if (isBlank(clientScope) || isBlank(pkg) || isPackageBlocked(pkg) || !SkillPolicy.isAllowedDisplayMode(displayMode)) {
            return new EffectiveGrant(false, false, false, 0L, new JSONArray());
        }
        try (Cursor gc = db.query("skill_grant", null,
                "client_scope=? AND app_package=? AND display_mode=?",
                new String[]{clientScope, pkg, displayMode}, null, null, null)) {
            if (gc.moveToFirst()) {
                boolean learn = gc.getInt(gc.getColumnIndexOrThrow("learn_enabled")) == 1;
                boolean replay = gc.getInt(gc.getColumnIndexOrThrow("replay_enabled")) == 1;
                long ep = gc.getLong(gc.getColumnIndexOrThrow("epoch"));
                JSONArray pages;
                try {
                    pages = new JSONArray(gc.getString(gc.getColumnIndexOrThrow("capture_pages")));
                } catch (Exception e) {
                    pages = new JSONArray();
                }
                if ((learn || replay) && "1".equals(getMeta(db, META_DEFAULT_ALLOW_CAPTURE, "0"))) {
                    // 兼容旧版本已保存但未勾选回图页的单应用授权：开启全局非敏感回图时自动补齐白名单页
                    if (!containsJsonString(pages.toString(), "orders_list")) pages.put("orders_list");
                    if (!containsJsonString(pages.toString(), "inbox_list")) pages.put("inbox_list");
                }
                return new EffectiveGrant(true, learn, replay, ep, pages);
            }
        }
        if ("1".equals(getMeta(db, META_DEFAULT_ALLOW_ALL, "0"))) {
            JSONArray pages = new JSONArray();
            if ("1".equals(getMeta(db, META_DEFAULT_ALLOW_CAPTURE, "0"))) {
                pages.put("orders_list");
                pages.put("inbox_list");
            }
            return new EffectiveGrant(true, true, true, globalEpoch, pages);
        }
        return new EffectiveGrant(false, false, false, 0L, new JSONArray());
    }

    private long readGrantEpoch(SQLiteDatabase db, String clientScope, String pkg, String displayMode) {
        EffectiveGrant eg = resolveEffectiveGrantLocked(db, clientScope, pkg, displayMode, getGlobalEpochLocked(db));
        return eg.exists ? eg.grantEpoch : 0L;
    }

    private long readGrantEpochIfLearnAllowed(SQLiteDatabase db, String clientScope, String pkg, String displayMode) {
        EffectiveGrant eg = resolveEffectiveGrantLocked(db, clientScope, pkg, displayMode, getGlobalEpochLocked(db));
        return (eg.exists && eg.learnEnabled) ? eg.grantEpoch : 0L;
    }

    private boolean hasGrant(SQLiteDatabase db, String clientScope, String pkg, String displayMode) {
        return readGrantEpoch(db, clientScope, pkg, displayMode) > 0L;
    }

    private static final class ExistingSkill {
        final String skillId;
        final String state;
        final int activeRevision;
        final int shadowMatches;

        ExistingSkill(String skillId, String state, int activeRevision, int shadowMatches) {
            this.skillId = skillId;
            this.state = state;
            this.activeRevision = activeRevision;
            this.shadowMatches = shadowMatches;
        }
    }

    private ExistingSkill findExistingSkill(SQLiteDatabase db, String clientScope, String pkg, String displayMode,
                                            String intent, String pageKey) {
        try (Cursor c = db.query("skill", new String[]{"skill_id", "state", "active_revision", "shadow_matches"},
                "client_scope=? AND app_package=? AND display_mode=? AND intent=? AND page_key=?",
                new String[]{clientScope, pkg, displayMode, intent, pageKey == null ? "" : pageKey},
                null, null, "CASE WHEN state='enabled' THEN 0 ELSE 1 END, created_at DESC", "1")) {
            if (!c.moveToFirst()) return null;
            return new ExistingSkill(c.getString(0), c.getString(1), c.getInt(2), c.getInt(3));
        }
    }

    private String loadRevisionAppVersion(SQLiteDatabase db, String skillId, int rev) {
        try (Cursor c = db.query("skill_revision", new String[]{"app_version"},
                "skill_id=? AND revision=?", new String[]{skillId, String.valueOf(rev)}, null, null, null)) {
            return c.moveToFirst() ? c.getString(0) : "";
        }
    }

    private int nextRevisionFor(SQLiteDatabase db, String skillId) {
        return scalarInt(db, "SELECT COALESCE(MAX(revision), 0) + 1 FROM skill_revision WHERE skill_id=?", new String[]{skillId});
    }

    private int countClientSkills(SQLiteDatabase db, String clientScope) {
        return scalarInt(db, "SELECT COUNT(*) FROM skill WHERE client_scope=?", new String[]{clientScope});
    }

    private List<String> querySkillIds(SQLiteDatabase db, String where, String[] args) {
        List<String> out = new ArrayList<>();
        try (Cursor c = db.query("skill", new String[]{"skill_id"}, where, args, null, null, null)) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        return out;
    }

    private int[] recent20SuccessAndTotal(SQLiteDatabase db, String skillId) {
        int ok = 0;
        int total = 0;
        try (Cursor c = db.rawQuery(
                "SELECT result_code FROM skill_run WHERE skill_id=? AND result_code NOT IN ('shadow_match','shadow_mismatch','denied','revoked','timeout') ORDER BY created_at DESC LIMIT 20",
                new String[]{skillId})) {
            while (c.moveToNext()) {
                total++;
                if ("success".equals(c.getString(0))) ok++;
            }
        }
        return new int[]{ok, total};
    }

    private JSONArray listRecentFailureCodes(SQLiteDatabase db, String skillId, int limit) {
        JSONArray arr = new JSONArray();
        try (Cursor c = db.rawQuery(
                "SELECT result_code, failed_step, created_at FROM skill_run WHERE skill_id=? AND result_code NOT IN ('success','shadow_match') ORDER BY created_at DESC LIMIT ?",
                new String[]{skillId, String.valueOf(limit)})) {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("result_code", c.getString(0));
                o.put("failed_step", c.getInt(1));
                o.put("created_at", c.getLong(2));
                arr.put(o);
            }
        } catch (Exception ignored) {
        }
        return arr;
    }

    private boolean containsJsonString(String arrJson, String target) {
        if (isBlank(arrJson) || isBlank(target)) return false;
        try {
            JSONArray a = new JSONArray(arrJson);
            for (int i = 0; i < a.length(); i++) {
                if (target.equals(a.optString(i))) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private int scalarInt(SQLiteDatabase db, String sql, String[] args) {
        try (Cursor c = db.rawQuery(sql, args)) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        }
    }

    private long scalarLong(SQLiteDatabase db, String sql, String[] args) {
        try (Cursor c = db.rawQuery(sql, args)) {
            return c.moveToFirst() ? c.getLong(0) : 0L;
        }
    }

    private String resolvePackageName(String appQuery) {
        if (isBlank(appQuery)) return "";
        String trimmed = appQuery.trim();
        if (trimmed.contains(".") && !trimmed.contains(" ")) return trimmed;
        String q = trimmed.toLowerCase(Locale.ROOT);
        if (q.equals("京东") || q.equals("京东商城") || q.equals("jd")) return "com.jingdong.app.mall";
        if (q.equals("小象超市") || q.equals("美团买菜")) return "com.meituan.retail.v.android";
        if (q.equals("outlook") || q.equals("微软邮箱")) return "com.microsoft.office.outlook";
        if (q.equals("淘宝") || q.equals("手机淘宝")) return "com.taobao.taobao";
        if (q.equals("盒马") || q.equals("盒马鲜生")) return "com.wudaokou.hippo";
        if (q.equals("大众点评")) return "com.dianping.v1";
        if (q.equals("美团")) return "com.sankuai.meituan";
        try {
            PackageManager pm = appCtx.getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN, null);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> list = pm.queryIntentActivities(main, 0);
            String partialMatch = "";
            for (ResolveInfo ri : list) {
                if (ri.activityInfo == null) continue;
                CharSequence lbl = ri.loadLabel(pm);
                if (lbl == null) continue;
                String ls = lbl.toString().trim().toLowerCase(Locale.ROOT);
                if (ls.equals(q)) {
                    return ri.activityInfo.packageName;
                }
                if (partialMatch.isEmpty() && (ls.contains(q) || q.contains(ls))) {
                    partialMatch = ri.activityInfo.packageName;
                }
            }
            if (!partialMatch.isEmpty()) return partialMatch;
        } catch (Throwable ignored) {
        }
        return trimmed;
    }

    private String resolveAppVersion(String pkg) {
        if (isBlank(pkg)) return "";
        try {
            PackageInfo pi = appCtx.getPackageManager().getPackageInfo(pkg, 0);
            if (pi != null && pi.versionName != null) return pi.versionName;
        } catch (Throwable ignored) {
        }
        return "";
    }

    private String currentLocaleTag() {
        try {
            return Locale.getDefault().toLanguageTag();
        } catch (Throwable t) {
            return "zh-CN";
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static final class DbHelper extends SQLiteOpenHelper {
        DbHelper(Context ctx, String name) {
            super(ctx, name, null, DB_VERSION);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE skill_meta (k TEXT PRIMARY KEY, val TEXT NOT NULL)");
            db.execSQL("INSERT INTO skill_meta(k, val) VALUES ('" + META_GLOBAL_EPOCH + "', '1')");
            db.execSQL("INSERT INTO skill_meta(k, val) VALUES ('" + META_AUTO_LEARN + "', '0')");
            db.execSQL("INSERT INTO skill_meta(k, val) VALUES ('" + META_AUTO_REPLAY + "', '0')");
            db.execSQL("INSERT INTO skill_meta(k, val) VALUES ('" + META_CROSS_CLIENT_SHARE + "', '0')");

            db.execSQL("CREATE TABLE skill ("
                    + "skill_id TEXT PRIMARY KEY,"
                    + "client_scope TEXT NOT NULL,"
                    + "app_package TEXT NOT NULL,"
                    + "display_mode TEXT NOT NULL,"
                    + "locale TEXT NOT NULL DEFAULT '',"
                    + "intent TEXT NOT NULL,"
                    + "page_key TEXT NOT NULL DEFAULT '',"
                    + "source TEXT NOT NULL,"
                    + "state TEXT NOT NULL,"
                    + "active_revision INTEGER NOT NULL DEFAULT 0,"
                    + "prev_verified_revision INTEGER NOT NULL DEFAULT 0,"
                    + "epoch INTEGER NOT NULL DEFAULT 1,"
                    + "shadow_matches INTEGER NOT NULL DEFAULT 0,"
                    + "consecutive_failures INTEGER NOT NULL DEFAULT 0,"
                    + "created_at INTEGER NOT NULL,"
                    + "last_used_at INTEGER NOT NULL DEFAULT 0)");
            db.execSQL("CREATE INDEX idx_skill_lookup ON skill(client_scope, app_package, display_mode, locale, intent, page_key)");

            db.execSQL("CREATE TABLE skill_revision ("
                    + "skill_id TEXT NOT NULL,"
                    + "revision INTEGER NOT NULL,"
                    + "schema_version INTEGER NOT NULL,"
                    + "app_version TEXT NOT NULL DEFAULT '',"
                    + "template_json TEXT NOT NULL,"
                    + "structure_digest TEXT NOT NULL,"
                    + "created_at INTEGER NOT NULL,"
                    + "PRIMARY KEY (skill_id, revision))");

            db.execSQL("CREATE TABLE skill_run ("
                    + "skill_id TEXT NOT NULL,"
                    + "revision INTEGER NOT NULL,"
                    + "run_id TEXT NOT NULL,"
                    + "result_code TEXT NOT NULL,"
                    + "failed_step INTEGER NOT NULL DEFAULT -1,"
                    + "duration_ms INTEGER NOT NULL DEFAULT 0,"
                    + "llm_calls INTEGER NOT NULL DEFAULT 0,"
                    + "created_at INTEGER NOT NULL,"
                    + "PRIMARY KEY (skill_id, revision, run_id))");

            db.execSQL("CREATE TABLE skill_grant ("
                    + "client_scope TEXT NOT NULL,"
                    + "app_package TEXT NOT NULL,"
                    + "display_mode TEXT NOT NULL,"
                    + "learn_enabled INTEGER NOT NULL DEFAULT 0,"
                    + "replay_enabled INTEGER NOT NULL DEFAULT 0,"
                    + "capture_pages TEXT NOT NULL DEFAULT '[]',"
                    + "epoch INTEGER NOT NULL DEFAULT 1,"
                    + "PRIMARY KEY (client_scope, app_package, display_mode))");

            db.execSQL("CREATE TABLE skill_share ("
                    + "share_id TEXT PRIMARY KEY,"
                    + "owner_client TEXT NOT NULL,"
                    + "grantee_client TEXT NOT NULL,"
                    + "app_package TEXT NOT NULL,"
                    + "display_mode TEXT NOT NULL,"
                    + "skill_id TEXT NOT NULL,"
                    + "pinned_revision INTEGER NOT NULL,"
                    + "owner_epoch INTEGER NOT NULL,"
                    + "grantee_epoch INTEGER NOT NULL,"
                    + "skill_epoch INTEGER NOT NULL,"
                    + "enabled INTEGER NOT NULL DEFAULT 1,"
                    + "created_at INTEGER NOT NULL)");
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            // 未来升级遵循只增不删、保留授权与持久化代次边界
        }
    }
}

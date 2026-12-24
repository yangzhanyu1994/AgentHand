package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Rect;
import android.os.SystemClock;
import android.text.InputType;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.SurroundingText;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
public class DirectInputTest {
    private static final String APP = "example.editor";
    private static final String TEXT = " 한글 你好 日本語 👋 ";
    private static final int SEARCH = EditorInfo.IME_ACTION_SEARCH;
    private A11y a;
    private RpcDispatcher rpc;
    private FakeConnection connection;
    private JSONObject request;
    private AccessibilityWindowInfo app;

    private static final class FakeConnection implements ImeEditor.Connection {
        String value = "original";
        int reads, writes, submits, start = 2, end = 2, offset;
        boolean ignoreSelection, ignoreCommit;
        int nullAt;
        Runnable onRead, onCommit;

        public SurroundingText read(int limit) {
            reads++;
            if (onRead != null) onRead.run();
            if (reads == nullAt) return null;
            return new SurroundingText(value, start, end, offset);
        }
        public void selectAll() { if (!ignoreSelection) select(value.length(), 0); }
        public void select(int s, int e) { start = s; end = e; }
        public void commit(String text) {
            writes++;
            if (ignoreCommit) return;
            value = value.substring(0, Math.min(start, end)) + text + value.substring(Math.max(start, end));
            start = end = value.length();
            if (onCommit != null) onCommit.run();
        }
        public void submit(int action) {
            assertEquals(SEARCH, action);
            submits++;
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1));
        }
    }

    private void bind(String pkg, int type, int options) {
        EditorInfo info = new EditorInfo();
        info.packageName = pkg;
        info.inputType = type;
        info.imeOptions = options;
        ReflectionHelpers.setField(a.service, "currentEditor", new ImeEditor(info, connection));
    }

    private void windows(boolean keyboard, boolean candidate) {
        a.clear();
        if (keyboard) a.window(AccessibilityWindowInfo.TYPE_INPUT_METHOD, "Keyboard",
                new Rect(0, 300, 320, 480), Node.of("ime", "Keyboard", 0, 300, 320, 480));
        Node root = Node.of(APP, "Canvas", 0, 0, 320, 300);
        if (candidate) root.add(Node.of(APP, "EditText", 0, 10, 120, 40).edit());
        app = a.app("Editor", root);
        // Framework findFocus requires a sealed node, as returned by Android.
        ReflectionHelpers.callInstanceMethod(root.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
    }

    @Before public void setup() throws Exception {
        TestApp.reset();
        A11y.reset();
        a = new A11y();
        PhoneAccessibilityService.instance = a.service;
        rpc = new RpcDispatcher(a.service);
        connection = new FakeConnection();
        windows(true, false);
        bind(APP, InputType.TYPE_CLASS_TEXT, SEARCH);
        request = new JSONObject().put("text", TEXT).put("ime_fallback", true)
                .put("submit", true).put("return_tree", false);
    }

    private JSONObject type() {
        return rpc.dispatch("type", request, SystemClock.uptimeMillis() + 5000, "test", 0);
    }

    private void refused(String code) throws Exception {
        JSONObject result = type();
        assertEquals(result.toString(), code, result.optString("error_code"));
        assertEquals("not_sent", result.getString("outcome"));
        assertFalse(result.has("screen"));
        assertEquals(0, connection.writes + connection.submits);
    }

    @Test @Config(sdk = {33, 35}) public void replaceAndAppend() throws Exception {
        JSONObject edit = type();
        assertEquals(edit.toString(), "ime_direct", edit.optString("method"));
        assertTrue(edit.getBoolean("value_matches"));
        assertEquals("editor_action", edit.getString("submit_method"));
        assertEquals(TEXT, connection.value);
        assertFalse(edit.has("screen") || edit.has("value_before") || edit.has("value"));
        request.put("append", true).put("submit", false).put("text", "!");
        assertEquals("sent", type().getString("outcome"));
        assertEquals(TEXT + "!", connection.value);
        assertEquals(1, connection.submits);
    }

    @Test public void defaultExplicitAndCandidateRequestsNeverFallThrough() throws Exception {
        request.remove("ime_fallback");
        refused("no_focused_field");
        request.put("ime_fallback", "true");
        refused("no_focused_field");
        request.put("ime_fallback", true).put("node_id", 1234);
        refused("stale_node");
        request.remove("node_id");
        request.put("target", new JSONObject());
        refused("invalid_args");
        request.remove("target");
        request.remove("text");
        refused("no_focused_field");
        windows(true, true);
        request.put("text", TEXT).put("return_tree", true);
        JSONObject result = type();
        assertEquals("no_focused_field", result.getString("error_code"));
        assertEquals(1, result.getJSONArray("candidates").length());
        assertTrue(result.has("screen"));
        assertEquals(0, connection.reads);
    }

    @Test public void focusHintsDistinguishCandidatesAndSubmitOnlyWithoutReadingText() throws Exception {
        request.remove("ime_fallback");
        assertTrue(type().getString("hint").contains("ime_fallback:true"));
        windows(false, false);
        assertFalse(type().getString("hint").contains("ime_fallback"));
        windows(true, true);
        assertTrue(type().getString("hint").contains("only if"));
        windows(true, false);
        request.put("ime_fallback", true).remove("text");
        assertTrue(type().getString("hint").contains("requires text"));
        assertEquals(0, connection.reads + connection.writes + connection.submits);
    }

    @Test public void explicitPasswordFieldNeverReadsTheConnection() throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().password().text("hidden");
        a.clear().app("Login", field);
        a.service.captureScreen(new JSONObject());
        request.put("node_id", 1001).put("submit", false);
        shadowOf(field.info).setOnPerformActionListener((action, args) -> false);
        refused("set_text_failed");
        request.put("append", true);
        refused("append_unsupported");
        assertEquals(0, connection.reads);
    }

    @Test public void explicitNodeStillPrefersSetText() throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text("before");
        a.clear().app("Editor", field);
        a.service.captureScreen(new JSONObject());
        request.put("node_id", 1001).put("submit", false);
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            if (action != android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT) return false;
            field.text(TEXT);
            return true;
        });
        JSONObject result = type();
        assertEquals(result.toString(), "set_text", result.optString("method"));
        assertEquals("before", result.getString("value_before"));
        assertTrue(result.getBoolean("value_matches"));
        assertEquals(0, connection.reads);
    }

    // Let the service finish its bounded waits for a delayed editor or a mismatching field.
    private JSONObject typeWithClock() throws Exception {
        Thread clock = new Thread(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    Thread.sleep(5);
                    org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(25));
                }
            } catch (InterruptedException done) {
                Thread.currentThread().interrupt();
            }
        });
        clock.start();
        try {
            return type();
        } finally {
            clock.interrupt();
            clock.join(1000);
        }
    }

    @Test public void passwordSubmitRequiresMatchingDisplayedLength() throws Exception {
        checkPasswordSubmit("a👋b", "•••", false);
    }

    @Test public void clearedPasswordMatchesWhenOnlyHintIsShown() throws Exception {
        checkPasswordSubmit("", "Password", true);
    }

    @Test public void clearedPasswordMatchesWhenNodeTextIsNull() throws Exception {
        checkPasswordSubmit("", null, false);
    }

    private void checkPasswordSubmit(String input, String shown, boolean showingHint) throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().password();
        field.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER);
        a.clear().app("Login", field);
        a.service.captureScreen(new JSONObject());
        bind(APP, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, EditorInfo.IME_ACTION_DONE);
        request.remove("ime_fallback");
        request.put("node_id", 1001).put("text", input);
        int[] enters = {0};
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                field.text(shown);
                field.info.setShowingHintText(showingHint);
                return true;
            }
            if (action != AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId()) return false;
            enters[0]++;
            return true;
        });
        JSONObject ok = typeWithClock();
        assertTrue(ok.toString(), ok.getBoolean("value_matches"));
        assertTrue(ok.getBoolean("submit_sent"));
        assertTrue(ok.getBoolean("value_masked"));
        assertFalse(ok.has("value") || ok.has("value_before"));
        assertEquals(1, enters[0]);
        request.put("text", "mismatch");
        JSONObject mismatch = typeWithClock();
        assertFalse(mismatch.getBoolean("value_matches"));
        assertFalse(mismatch.getBoolean("submit_sent"));
        assertFalse(mismatch.has("value") || mismatch.has("value_before"));
        assertEquals(1, enters[0]);
        assertEquals(0, connection.reads);
    }

    @Test public void oldPasswordSessionDoesNotFollowFocusIntoUsername() throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().text("user");
        a.clear().app("Login", field);
        a.service.captureScreen(new JSONObject());
        bind(APP, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, SEARCH);
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            if (action == AccessibilityNodeInfo.ACTION_FOCUS) field.focus();
            else if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                field.text(args.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE).toString());
            } else return false;
            return true;
        });
        request.put("node_id", 1001).put("submit", false).put("append", true).put("text", "123");
        JSONObject result = typeWithClock();
        assertEquals(result.toString(), "user123", result.optString("value"));
        assertFalse(result.has("value_masked"));
        assertEquals(0, connection.reads);
    }

    @Test public void nodeConnectionUsesNodeVerificationForNumbersLongAndFormattedValues() throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text(connection.value);
        a.clear().app("Editor", field);
        a.service.captureScreen(new JSONObject());
        request.remove("ime_fallback");
        request.put("node_id", 1001).put("submit", false);
        shadowOf(field.info).setOnPerformActionListener((action, args) -> false);
        connection.onCommit = () -> field.text(connection.value);
        for (int inputType : new int[] {InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE,
                InputType.TYPE_NULL, InputType.TYPE_CLASS_TEXT}) {
            bind(APP, inputType, SEARCH);
            request.put("text", inputType == InputType.TYPE_CLASS_TEXT ? "x".repeat(5000) : "12345");
            JSONObject result = typeWithClock();
            assertEquals(result.toString(), "ime_commit", result.optString("method"));
            assertTrue(result.getBoolean("value_matches"));
        }
        connection.onCommit = () -> field.text("FORMATTED");
        request.put("submit", true).put("text", "formatted");
        JSONObject result = typeWithClock();
        assertEquals("sent", result.getString("outcome"));
        assertEquals("FORMATTED", result.getString("value"));
        assertFalse(result.getBoolean("value_matches"));
        assertFalse(result.getBoolean("submit_sent"));
    }

    @Test public void verifyWindowAndPackage() throws Exception {
        for (String pkg : new String[] {null, "", "other"}) {
            bind(pkg, 1, SEARCH);
            refused("no_focused_field");
        }
        bind(APP, 1, SEARCH);
        windows(false, false);
        refused("no_focused_field");
        windows(true, false);
        shadowOf(app).setFocused(false);
        refused("no_focused_field");
        windows(true, false);
        a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Popup", new Rect(0, 0, 80, 40),
                Node.of(APP, "Popup", 0, 0, 80, 40));
        refused("no_focused_field");
        assertEquals(0, connection.reads);
    }

    @Test public void guardsPrecedeAnyRead() throws Exception {
        bind(BridgeService.PACKAGE, 1, SEARCH);
        refused("protected_ui");
        bind("com.x8bit.bitwarden", 1, SEARCH);
        refused("blocked_app");
        bind(APP, InputType.TYPE_NULL, SEARCH);
        refused("ime_unsupported");
        for (int type : new int[] {
                1 | InputType.TYPE_TEXT_VARIATION_PASSWORD, 1 | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                1 | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD}) {
            bind(APP, type, SEARCH);
            refused("ime_password");
            request.put("append", true);
            refused("ime_password");
        }
        assertEquals(0, connection.reads);
    }

    @Test public void incompleteTextAndLostSelection() throws Exception {
        connection.nullAt = 1;
        refused("ime_text_unavailable");
        connection.offset = -1;
        refused("ime_text_incomplete");
        connection.offset = 10;
        refused("ime_text_incomplete");
        connection.offset = 0;
        connection.ignoreSelection = true;
        assertEquals("unknown", type().getString("outcome"));
        assertEquals(0, connection.writes + connection.submits);
    }

    @Test public void samePackageRestartAndPauseStopTheEdit() throws Exception {
        connection.onRead = () -> bind(APP, 1, SEARCH);
        refused("ime_changed");
        connection.onRead = () -> TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        refused("paused");
    }

    @Test public void noSubmitAfterMismatchOrLossOfConnection() throws Exception {
        connection.ignoreCommit = true;
        JSONObject mismatch = type();
        assertEquals("unknown", mismatch.getString("outcome"));
        assertFalse(mismatch.getBoolean("value_matches"));
        connection.ignoreCommit = false;
        connection.nullAt = connection.reads + 3;
        JSONObject lost = type();
        assertTrue(lost.isNull("value_matches"));
        assertEquals("unknown", lost.getString("outcome"));
        assertFalse(lost.getBoolean("submit_sent"));
        assertEquals(0, connection.submits);
    }

    @Test public void noSyntheticEnter() throws Exception {
        for (int options : new int[] {SEARCH | EditorInfo.IME_FLAG_NO_ENTER_ACTION,
                EditorInfo.IME_ACTION_NONE, EditorInfo.IME_ACTION_NEXT, EditorInfo.IME_ACTION_UNSPECIFIED}) {
            bind(APP, 1, options);
            assertEquals("no_ime_action", type().getString("submit_reason"));
        }
        bind(APP, 1 | InputType.TYPE_TEXT_FLAG_MULTI_LINE, SEARCH);
        assertFalse(type().getBoolean("submit_sent"));
        assertEquals(0, connection.submits);
    }

    @Test public void pauseAfterCommitStopsSubmitAndReportsUncertainty() throws Exception {
        connection.onRead = () -> {
            if (connection.writes > 0) TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        };
        JSONObject result = type();
        assertEquals("paused", result.getString("error_code"));
        assertEquals("unknown", result.getString("outcome"));
        assertFalse(result.getBoolean("submit_sent"));
        assertEquals(1, connection.writes);
        assertEquals(0, connection.submits);
    }

    @Test public void missingSessionAndCappedText() throws Exception {
        connection.value = "X".repeat(4096);
        refused("ime_text_incomplete");
        ReflectionHelpers.setField(a.service, "currentEditor", null);
        refused("no_focused_field");
    }

    @Test @Config(sdk = {28, 32}) public void legacyAndroidNeverUsesTheConnection() throws Exception {
        refused("no_focused_field");
        assertEquals(0, connection.reads);
    }

    @Test public void multilineChinesePasteFallbackAndRestoreClipboard() throws Exception {
        ClipboardManager cm = (ClipboardManager) a.service.getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("user", "original-clip"));
        String poem = "床前明月光\n疑是地上霜\n举头望明月\n低头思故乡";
        Node field = Node.of("com.samsung.android.app.notes", "EditText", 0, 0, 320, 400).edit().focus();
        a.clear().app("Samsung Notes", field);
        a.service.captureScreen(new JSONObject());
        ReflectionHelpers.setField(a.service, "currentEditor", null);
        request.remove("ime_fallback");
        request.put("node_id", 1001).put("submit", false).put("text", poem);
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) return false;
            if (action == AccessibilityNodeInfo.ACTION_PASTE) {
                ClipData clip = cm.getPrimaryClip();
                assertNotNull(clip);
                assertTrue(clip.getItemCount() > 0);
                field.text(clip.getItemAt(0).getText().toString());
                return true;
            }
            return false;
        });
        JSONObject result = typeWithClock();
        assertEquals(result.toString(), "sent", result.optString("outcome"));
        assertEquals(result.toString(), "clipboard_paste", result.optString("method"));
        assertTrue(result.getBoolean("value_matches"));
        assertEquals(poem, result.getString("value"));
        // 粘贴完成后应恢复用户原有剪贴板
        assertEquals("original-clip", cm.getPrimaryClip().getItemAt(0).getText().toString());
    }

    @Test public void pasteFallbackAppendOnlyPastesDeltaWithoutDuplicating() throws Exception {
        ClipboardManager cm = (ClipboardManager) a.service.getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("user", "keep-clip"));
        Node field = Node.of("com.samsung.android.app.notes", "EditText", 0, 0, 320, 400)
                .edit().focus().text("第一首\n");
        a.clear().app("Samsung Notes", field);
        a.service.captureScreen(new JSONObject());
        ReflectionHelpers.setField(a.service, "currentEditor", null);
        request.remove("ime_fallback");
        request.put("node_id", 1001).put("submit", false).put("append", true).put("text", "第二首\n");
        int[] selStart = {-1}, selEnd = {-1};
        String[] pastedClip = {null};
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) return false;
            if (action == AccessibilityNodeInfo.ACTION_SET_SELECTION) {
                selStart[0] = args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT);
                selEnd[0] = args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT);
                return true;
            }
            if (action == AccessibilityNodeInfo.ACTION_PASTE) {
                pastedClip[0] = cm.getPrimaryClip().getItemAt(0).getText().toString();
                field.text(field.info.getText().toString() + pastedClip[0]);
                return true;
            }
            return false;
        });
        JSONObject result = typeWithClock();
        assertEquals(result.toString(), "sent", result.optString("outcome"));
        assertEquals("clipboard_paste", result.optString("method"));
        assertEquals(4, selStart[0]);
        assertEquals(4, selEnd[0]);
        assertEquals("第二首\n", pastedClip[0]);
        assertEquals("第一首\n第二首\n", result.getString("value"));
        assertTrue(result.getBoolean("value_matches"));
        assertEquals("keep-clip", cm.getPrimaryClip().getItemAt(0).getText().toString());
    }

    @Test public void pasteFallbackFailureDistinguishesPasteRejectedFromPasswordField() throws Exception {
        ClipboardManager cm = (ClipboardManager) a.service.getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("user", "untouched"));
        Node field = Node.of("com.samsung.android.app.notes", "EditText", 0, 0, 320, 400).edit().focus();
        a.clear().app("Samsung Notes", field);
        a.service.captureScreen(new JSONObject());
        ReflectionHelpers.setField(a.service, "currentEditor", null);
        request.remove("ime_fallback");
        request.put("node_id", 1001).put("submit", false).put("text", "测试正文");
        shadowOf(field.info).setOnPerformActionListener((action, args) -> false);
        JSONObject pasteErr = typeWithClock();
        assertEquals(pasteErr.toString(), "not_sent", pasteErr.optString("outcome"));
        assertEquals(pasteErr.toString(), "paste_failed", pasteErr.optString("error_code"));
        assertTrue(pasteErr.optBoolean("paste_attempted"));
        assertEquals("action_paste_rejected", pasteErr.optString("paste_stage"));
        assertEquals("untouched", cm.getPrimaryClip().getItemAt(0).getText().toString());

        // 密码框绝不尝试剪贴板降级，仍返回 set_text_failed
        Node pwd = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().password().text("hidden");
        a.clear().app("Login", pwd);
        JSONObject pwdCap = a.service.captureScreen(new JSONObject());
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[(\\d+)]").matcher(pwdCap.getString("tree"));
        assertTrue(pwdCap.toString(), m.find());
        int pwdNodeId = Integer.parseInt(m.group(1));
        request.put("node_id", pwdNodeId).put("text", "secret");
        shadowOf(pwd.info).setOnPerformActionListener((action, args) -> false);
        JSONObject pwdErr = typeWithClock();
        assertEquals(pwdErr.toString(), "set_text_failed", pwdErr.optString("error_code"));
        assertFalse(pwdErr.optBoolean("paste_attempted", true));
        assertEquals("untouched", cm.getPrimaryClip().getItemAt(0).getText().toString());
    }
}

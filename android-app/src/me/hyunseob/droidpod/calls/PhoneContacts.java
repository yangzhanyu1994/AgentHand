package me.hyunseob.droidpod.calls;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import me.hyunseob.droidpod.calls.ContactLookup.NumberMatcher;

/** READ_CONTACTS lookup for caller display and policy. */
public final class PhoneContacts {
    private static volatile boolean pinyinChecked;
    private static volatile Object pinyinTransliterator;
    private static volatile Method pinyinMethod;

    private PhoneContacts() {}

    /** 通过系统 ICU Transliterator（API 29+ 内置）将汉字转为无声调 ASCII 拼音，低版本或不可用时安全回退。 */
    private static String toAsciiPinyin(String text) {
        if (text == null || text.isEmpty()) return "";
        if (!pinyinChecked) {
            synchronized (PhoneContacts.class) {
                if (!pinyinChecked) {
                    try {
                        Class<?> cls = Class.forName("android.icu.text.Transliterator");
                        Method getInst = cls.getMethod("getInstance", String.class);
                        Object inst = getInst.invoke(null, "Han-Latin; Latin-ASCII;");
                        Method trans = cls.getMethod("transliterate", String.class);
                        pinyinTransliterator = inst;
                        pinyinMethod = trans;
                    } catch (Throwable ignored) {
                    }
                    pinyinChecked = true;
                }
            }
        }
        Object inst = pinyinTransliterator;
        Method trans = pinyinMethod;
        if (inst == null || trans == null) return "";
        try {
            Object out = trans.invoke(inst, text);
            return out instanceof String ? (String) out : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static ContactLookup lookup(Context ctx) {
        try {
            Cursor c = ctx.getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[] {ContactsContract.CommonDataKinds.Phone.NUMBER},
                    null, null, null);
            if (c == null) return ContactLookup.UNREADABLE;
            java.util.HashSet<String> keys = new java.util.HashSet<>();
            try {
                while (c.moveToNext()) {
                    String n = CallPolicy.incomingNumber(c.getString(0));
                    String key = CallPolicy.incomingMatchKey(n);
                    if (key != null) keys.add(key);
                }
            } finally {
                c.close();
            }
            NumberMatcher matcher = number -> {
                String key = CallPolicy.incomingMatchKey(number);
                return key != null && keys.contains(key);
            };
            return new ContactLookup(true, matcher);
        } catch (SecurityException e) {
            return ContactLookup.UNREADABLE;
        }
    }

    public static String displayName(Context ctx, String number) {
        if (number == null || number.isEmpty()) return "";
        try {
            Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number));
            try (Cursor c = ctx.getContentResolver().query(uri,
                    new String[] {ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) return c.getString(0);
            }
        } catch (SecurityException ignored) {
        }
        return "";
    }

    /** 通讯录按姓名查询结果（区分可读性与匹配状态）。 */
    public static final class NameLookup {
        public final boolean readable;
        public final CallPolicy.ContactMatchResult match;

        NameLookup(boolean readable, CallPolicy.ContactMatchResult match) {
            this.readable = readable;
            this.match = match;
        }
    }

    /** 按姓名检索通讯录，显式区分权限不足/不可读与未找到。 */
    public static NameLookup matchNameChecked(Context ctx, String name) {
        List<CallPolicy.ContactCandidate> all = new ArrayList<>();
        try (Cursor c = ctx.getContentResolver().query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[] {
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                },
                null, null, null)) {
            if (c == null) {
                boolean granted = ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED;
                if (!granted) {
                    return new NameLookup(false, new CallPolicy.ContactMatchResult(
                            CallPolicy.ContactMatchResult.Status.NOT_FOUND, null, java.util.Collections.emptyList()));
                }
            } else {
                while (c.moveToNext()) {
                    all.add(new CallPolicy.ContactCandidate(c.getString(0), c.getString(1)));
                }
            }
        } catch (SecurityException e) {
            return new NameLookup(false, new CallPolicy.ContactMatchResult(
                    CallPolicy.ContactMatchResult.Status.NOT_FOUND, null, java.util.Collections.emptyList()));
        }
        return new NameLookup(true, CallPolicy.matchContactByName(name, all, PhoneContacts::toAsciiPinyin));
    }

    /** 按姓名（含同音/谐音容错与包含匹配）检索通讯录候选，仅唯一命中时返回可直拨号码。 */
    public static CallPolicy.ContactMatchResult matchName(Context ctx, String name) {
        return matchNameChecked(ctx, name).match;
    }

    public static String numberForName(Context ctx, String name) {
        CallPolicy.ContactMatchResult res = matchName(ctx, name);
        return res.status == CallPolicy.ContactMatchResult.Status.UNIQUE ? res.unique.number : null;
    }

    public static java.util.List<String[]> listContacts(Context ctx) {
        java.util.ArrayList<String[]> out = new java.util.ArrayList<>();
        try (Cursor c = ctx.getContentResolver().query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[] {
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                },
                null, null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC")) {
            if (c == null) return out;
            java.util.HashSet<String> seen = new java.util.HashSet<>();
            while (c.moveToNext()) {
                String label = c.getString(0);
                String number = c.getString(1);
                String key = CallPolicy.incomingMatchKey(CallPolicy.incomingNumber(number));
                if (key == null || !seen.add(key)) continue;
                out.add(new String[] {label == null ? number : label, number});
            }
        } catch (SecurityException ignored) {
        }
        return out;
    }
}
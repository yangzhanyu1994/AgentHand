package me.hyunseob.droidpod.calls;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import me.hyunseob.droidpod.calls.ContactLookup.NumberMatcher;

/** READ_CONTACTS lookup for caller display and policy. */
public final class PhoneContacts {
    private PhoneContacts() {}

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

    public static String numberForName(Context ctx, String name) {
        if (name == null || name.trim().isEmpty()) return null;
        String want = name.trim();
        try (Cursor c = ctx.getContentResolver().query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[] {
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                },
                null, null, null)) {
            if (c == null) return null;
            while (c.moveToNext()) {
                if (want.equalsIgnoreCase(c.getString(0))) {
                    return CallPolicy.outgoingNumber(c.getString(1));
                }
            }
        } catch (SecurityException ignored) {
        }
        return null;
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
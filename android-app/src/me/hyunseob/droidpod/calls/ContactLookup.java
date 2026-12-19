package me.hyunseob.droidpod.calls;

/** Whether the address book can be read, and whether one number is already saved there. */
public final class ContactLookup {
    public final boolean readable;
    private final NumberMatcher matcher;

    public interface NumberMatcher {
        boolean matches(String number);
    }

    public static final ContactLookup UNREADABLE = new ContactLookup(false, null);
    public static final ContactLookup READABLE_NONE = new ContactLookup(true, number -> false);

    public ContactLookup(boolean readable, NumberMatcher matcher) {
        this.readable = readable;
        this.matcher = matcher;
    }

    public boolean matches(String number) {
        return readable && matcher != null && number != null && matcher.matches(number);
    }
}
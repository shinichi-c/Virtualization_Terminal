package com.android.internal.util;
public class Preconditions {
    public static <T> T checkNotNull(T ref) {
        if (ref == null) throw new NullPointerException();
        return ref;
    }
    public static <T> T checkNotNull(T ref, Object msg) {
        if (ref == null) throw new NullPointerException(String.valueOf(msg));
        return ref;
    }
}

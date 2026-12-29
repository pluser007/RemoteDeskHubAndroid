package com.freerdp.freerdpcore.application;

import androidx.collection.LongSparseArray;

/** Minimal session registry required by the official FreeRDP JNI callbacks. */
public final class GlobalApp {
    private static final LongSparseArray<SessionState> SESSIONS = new LongSparseArray<>();

    private GlobalApp() {}

    public static SessionState getSession(long instance) {
        return SESSIONS.get(instance);
    }

    public static void putSession(long instance, SessionState state) {
        SESSIONS.put(instance, state);
    }

    public static void removeSession(long instance) {
        SESSIONS.remove(instance);
    }
}

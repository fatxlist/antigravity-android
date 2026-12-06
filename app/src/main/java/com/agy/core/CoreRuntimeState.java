package com.agy.core;

import com.agy.runtime.RuntimeConfig;

import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/** Cross-component state shared by the service, the bridge and the UI. */
public final class CoreRuntimeState {

    private static final CopyOnWriteArrayList<Runnable> STATE_LISTENERS = new CopyOnWriteArrayList<>();
    private static final Object CSRF_LOCK = new Object();

    private CoreRuntimeState() {
    }

    /** Published once the core answers on its loopback port. */
    public static volatile String serverUrl = null;
    public static volatile int httpsPort = RuntimeConfig.DEFAULT_HTTPS_PORT;
    public static volatile String csrfToken = null;
    public static volatile int corePid = -1;

    /** Returns the active session CSRF token, generating one atomically if unset. */
    public static String getOrCreateCsrfToken() {
        String existing = csrfToken;
        if (existing != null && !existing.isEmpty()) {
            return existing;
        }
        synchronized (CSRF_LOCK) {
            existing = csrfToken;
            if (existing == null || existing.isEmpty()) {
                existing = UUID.randomUUID().toString();
                csrfToken = existing;
            }
            return existing;
        }
    }

    /** Clears the session CSRF token so a subsequent service lifecycle rotates it. */
    public static void resetCsrfToken() {
        synchronized (CSRF_LOCK) {
            csrfToken = null;
        }
    }

    /** Fail-closed startup error, surfaced to the UI instead of a hung splash. */
    public static volatile String lastError = null;
    /** True while an unexpected exit is being auto-restarted (transient, not fatal). */
    public static volatile boolean restarting = false;
    /** Bumped on every successful ready; the UI reloads the app when it changes. */
    public static volatile int readyGeneration = 0;
    /** True while CoreServerService is alive (used to guard deferred background work). */
    public static volatile boolean serviceActive = false;
    /** True while CoreServerService is performing an automatic idle shutdown. */
    public static volatile boolean idleStopping = false;

    public static void addStateListener(Runnable listener) {
        if (listener != null) {
            STATE_LISTENERS.addIfAbsent(listener);
        }
    }

    public static void removeStateListener(Runnable listener) {
        if (listener != null) {
            STATE_LISTENERS.remove(listener);
        }
    }

    public static void notifyStateChanged() {
        for (Runnable listener : STATE_LISTENERS) {
            try {
                listener.run();
            } catch (Throwable ignored) {
            }
        }
    }
}

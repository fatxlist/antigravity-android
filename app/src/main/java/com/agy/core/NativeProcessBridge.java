package com.agy.core;

public final class NativeProcessBridge {
    private static final boolean AVAILABLE;

    static {
        boolean loaded = false;
        try {
            System.loadLibrary("agy_jni");
            loaded = true;
        } catch (Throwable ignored) {
        }
        AVAILABLE = loaded;
    }

    private NativeProcessBridge() {}

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    public static boolean tryCpuTune(int pid, String profile, int nice) {
        if (!AVAILABLE || pid <= 1 || profile == null) {
            return false;
        }
        if (!"efficiency".equals(profile) && !"performance".equals(profile) && !"all".equals(profile)) {
            return false;
        }
        int clampedNice = Math.max(-20, Math.min(19, nice));
        try {
            return nativeCpuTune(pid, profile, clampedNice) == 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean tryMemReclaim(int pid, String mode, boolean anonOnly, int minKb) {
        if (!AVAILABLE || pid <= 1 || mode == null) {
            return false;
        }
        if (!"cold".equals(mode) && !"pageout".equals(mode) && !"both".equals(mode)) {
            return false;
        }
        try {
            return nativeMemReclaim(pid, mode, anonOnly, minKb) == 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean tryMemPrefetch(int pid) {
        if (!AVAILABLE || pid <= 1) {
            return false;
        }
        try {
            return nativeMemPrefetch(pid) == 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean setTimerslack(long slackNs) {
        if (!AVAILABLE) {
            return false;
        }
        long clamped = slackNs == 0L ? 0L : Math.max(1L, Math.min(50_000_000L, slackNs));
        try {
            return nativeSetTimerslack(clamped) == 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void cleanup() {
        if (!AVAILABLE) {
            return;
        }
        try {
            nativeCleanup();
        } catch (Throwable ignored) {
        }
    }

    private static native int nativeCpuTune(int pid, String profile, int nice);

    private static native int nativeMemReclaim(int pid, String mode, boolean anonOnly, int minKb);

    private static native int nativeMemPrefetch(int pid);

    private static native int nativeSetTimerslack(long slackNs);

    private static native void nativeCleanup();
}

package com.agy;

import java.io.File;
import java.nio.file.Files;

/** Shared assertions and temp-directory helpers for pure JVM unit tests. */
final class TestSupport {

    private static int passed = 0;

    private TestSupport() {
    }

    static int passed() {
        return passed;
    }

    static void check(String name, boolean cond) {
        if (!cond) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
    }

    static void checkEquals(String name, String expected, String actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAILED: " + name + " expected=<" + expected + "> actual=<" + actual + ">");
        }
        passed++;
    }

    static File createTempTestDir(String prefix) throws Exception {
        String envTmp = System.getenv("TMPDIR");
        File baseTmp = (envTmp != null && !envTmp.isEmpty() && new File(envTmp).isDirectory())
                ? new File(envTmp)
                : new File(System.getProperty("java.io.tmpdir"));
        return Files.createTempDirectory(baseTmp.toPath(), prefix).toFile();
    }

    static void deleteRecursively(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory() && !Files.isSymbolicLink(f.toPath())) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        f.delete();
    }
}

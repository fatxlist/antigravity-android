package com.agy;

import com.agy.bridge.AgentCompletionQueue;
import com.agy.bridge.AgentTaskTracker;
import com.agy.core.ConnectFrameReader;
import com.agy.core.CoreProcessSupervisor;
import com.agy.core.CoreRuntimeState;
import com.agy.core.WakeLockHolder;
import com.agy.gateway.handlers.ExecHandler;
import com.agy.gateway.handlers.PowerHandler;
import com.agy.oauth.AccountVaultStore;
import com.agy.runtime.CoreInstaller;
import com.agy.runtime.NetworkConfigWriter;
import com.agy.runtime.OnboardingSeeder;
import com.agy.ui.webview.LoopbackSidecarProxy;
import com.agy.util.AtomicFileWriter;
import com.agy.util.ProcessUtils;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import static com.agy.TestSupport.*;

/** Pure JVM unit tests (CoreLifecycleTests). */
final class CoreLifecycleTests {

    private CoreLifecycleTests() {
    }

    static void runAll() throws Exception {
        testNativeObserverComponents();
        testNativeObserverCapacityAndEviction();
        testCoreInstallerWarmLaunchFastPath();
        testCoreInstallerWipeHandlesSymlinks();
        testCoreRuntimeStateCsrfToken();
        testWakeLockHolderLeases();
        testPhase1ProcessDrainAndPowerTimeout();
        testPhase2RuntimeHardening();
        testPhase3StartupAndUnpackOptimizations();
        testPhase4EnvAgySync();
        testCoreIdleShutdownPolicyAndController();
        testMultiProcessCoreIpcAndReclaim();
    }

    private static void testNativeObserverComponents() throws Exception {
        // 1. ConnectFrameReader normal + oversized drain + EOF
        java.io.ByteArrayOutputStream reqOut = new java.io.ByteArrayOutputStream();
        byte[] samplePayload = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        ConnectFrameReader.writeRequest(reqOut, samplePayload);
        java.io.ByteArrayInputStream reqIn = new java.io.ByteArrayInputStream(reqOut.toByteArray());
        ConnectFrameReader.Frame frame = ConnectFrameReader.next(reqIn);
        check("ConnectFrameReader reads written frame", frame != null && !frame.truncated && !frame.isEndStream());
        checkEquals("ConnectFrameReader payload roundtrip", "{\"ok\":true}",
                new String(frame.payload, StandardCharsets.UTF_8));
        check("ConnectFrameReader clean EOF returns null", ConnectFrameReader.next(reqIn) == null);

        // Oversized frame (> MAX_MESSAGE_BYTES) drains cleanly and stays synchronized for next frame
        int overSize = ConnectFrameReader.MAX_MESSAGE_BYTES + 128;
        java.io.ByteArrayOutputStream multiOut = new java.io.ByteArrayOutputStream();
        multiOut.write(0);
        multiOut.write((overSize >>> 24) & 255);
        multiOut.write((overSize >>> 16) & 255);
        multiOut.write((overSize >>> 8) & 255);
        multiOut.write(overSize & 255);
        byte[] big = new byte[overSize];
        big[0] = '{';
        big[1] = '}';
        multiOut.write(big);
        ConnectFrameReader.writeRequest(multiOut, "{\"end\":true}".getBytes(StandardCharsets.UTF_8));
        java.io.ByteArrayInputStream multiIn = new java.io.ByteArrayInputStream(multiOut.toByteArray());
        ConnectFrameReader.Frame f1 = ConnectFrameReader.next(multiIn);
        ConnectFrameReader.Frame f2 = ConnectFrameReader.next(multiIn);
        check("ConnectFrameReader marks oversized truncated", f1 != null && f1.truncated && f1.payload.length == ConnectFrameReader.MAX_MESSAGE_BYTES);
        check("ConnectFrameReader stays synchronized after drain", f2 != null && "{\"end\":true}".equals(new String(f2.payload, StandardCharsets.UTF_8)));

        // 2. AgentTaskTracker transition filter
        AgentTaskTracker tracker = new AgentTaskTracker(1000L);
        check("initial IDLE does not emit FINISHED",
                tracker.observe("conv-1", AgentTaskTracker.IDLE, true, "", 100L).event == AgentTaskTracker.Event.NONE);
        check("RUNNING emits STARTED",
                tracker.observe("conv-1", AgentTaskTracker.RUNNING, false, "Reading", 200L).event == AgentTaskTracker.Event.STARTED);
        check("IDLE+fullyIdle emits FINISHED",
                tracker.observe("conv-1", AgentTaskTracker.IDLE, true, "", 500L).event == AgentTaskTracker.Event.FINISHED);
        check("stale WebView RUNNING within grace period ignored",
                tracker.observe("conv-1", AgentTaskTracker.RUNNING, false, "Reading", 1000L, false).event == AgentTaskTracker.Event.NONE);
        check("native RUNNING overrides grace period",
                tracker.observe("conv-1", AgentTaskTracker.RUNNING, false, "New", 1000L, true).event == AgentTaskTracker.Event.STARTED);

        // 3. AgentCompletionQueue dedup & visible suppression
        final long[] now = new long[]{10_000L};
        final List<String> posted = new java.util.ArrayList<>();
        final String[] visibleId = new String[]{""};
        AgentCompletionQueue q = new AgentCompletionQueue(
                new AgentCompletionQueue.Clock() {
                    @Override public long now() { return now[0]; }
                },
                new AgentCompletionQueue.Scheduler() {
                    @Override public void schedule(Runnable task, long delayMs) {
                        if (delayMs == 0L) {
                            task.run();
                        }
                    }
                    @Override public void cancel(Runnable task) {}
                },
                new AgentCompletionQueue.Output() {
                    @Override public boolean isVisible(String id) { return id.equals(visibleId[0]); }
                    @Override public boolean post(AgentCompletionQueue.Entry entry, boolean headsUp) {
                        posted.add(entry.id + ":" + headsUp);
                        return true;
                    }
                    @Override public void save(List<AgentCompletionQueue.Entry> pending) {}
                },
                Collections.<AgentCompletionQueue.Entry>emptyList());
        visibleId[0] = "chat-open";
        q.enqueue(new AgentCompletionQueue.Entry("chat-open", 1000L, true));
        check("visible chat suppresses headsUp", posted.size() == 1 && "chat-open:false".equals(posted.get(0)));
        q.enqueue(new AgentCompletionQueue.Entry("chat-bg", 2000L, true));
        check("background chat posts headsUp", posted.size() == 2 && "chat-bg:true".equals(posted.get(1)));

        // 4. Cross-source completion deduplication
        com.agy.bridge.AgentNotifications.resetCompletionDedupeForTest();
        check("first completion claim succeeds",
                com.agy.bridge.AgentNotifications.tryClaimCompletionSlot("conv-dedupe-1", 50_000L));
        check("duplicate completion within 45s suppressed",
                !com.agy.bridge.AgentNotifications.tryClaimCompletionSlot("conv-dedupe-1", 60_000L));
        check("completion after 45s window allowed",
                com.agy.bridge.AgentNotifications.tryClaimCompletionSlot("conv-dedupe-1", 100_000L));
    }

    private static void testNativeObserverCapacityAndEviction() {
        check("NativeAgentStateObserver MAX_WATCHES optimized to 4",
                com.agy.core.NativeAgentStateObserver.MAX_WATCHES == 4);
        java.util.LinkedHashMap<String, String> map = new java.util.LinkedHashMap<>();
        map.put("c1", "w1");
        map.put("c2", "w2");
        map.put("c3", "w3");
        check("does not evict below capacity",
                com.agy.core.NativeAgentStateObserver.evictOldestIfAtCapacity(
                        map, com.agy.core.NativeAgentStateObserver.MAX_WATCHES) == null);
        map.put("c4", "w4");
        String evicted = com.agy.core.NativeAgentStateObserver.evictOldestIfAtCapacity(
                map, com.agy.core.NativeAgentStateObserver.MAX_WATCHES);
        checkEquals("evicts oldest watch when at MAX_WATCHES", "c1", evicted);
        check("evicted entry removed cleanly", map.size() == 3 && !map.containsKey("c1"));
    }

    private static void testCoreInstallerWarmLaunchFastPath() throws Exception {
        File tmpDir = createTempTestDir("agy_warm_fastpath_");
        try {
            File appData = new File(tmpDir, "appData");
            File binDir = new File(tmpDir, "bin");
            appData.mkdirs();
            binDir.mkdirs();

            check("warm fast path false when state/bridge files missing",
                    !CoreInstaller.isWarmLaunchFastPathReady(appData, binDir, false));

            Files.write(new File(appData, "jetski_state.pbtxt").toPath(), "x".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(appData, "antigravity_state.pbtxt").toPath(), "x".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(binDir, "bash").toPath(), "#!/system/bin/sh\n".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(binDir, "xdg-open").toPath(), "#!/system/bin/sh\n".getBytes(StandardCharsets.UTF_8));

            check("warm fast path true without env when critical files exist",
                    CoreInstaller.isWarmLaunchFastPathReady(appData, binDir, false));
            check("warm fast path false with env when .agy-bridges missing",
                    !CoreInstaller.isWarmLaunchFastPathReady(appData, binDir, true));

            Files.write(new File(binDir, ".agy-bridges").toPath(), "7\n".getBytes(StandardCharsets.UTF_8));
            check("warm fast path true with env when .agy-bridges present",
                    CoreInstaller.isWarmLaunchFastPathReady(appData, binDir, true));
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testCoreInstallerWipeHandlesSymlinks() throws Exception {
        File tmpDir = createTempTestDir("agy_wipe_symlinks_");
        try {
            File filesDir = new File(tmpDir, "files");
            File runtimeDir = new File(filesDir, "runtime");
            File binDir = new File(runtimeDir, "bin");
            File geminiDir = new File(filesDir, ".gemini");
            File externalDir = new File(tmpDir, "external_dir");
            binDir.mkdirs();
            geminiDir.mkdirs();
            externalDir.mkdirs();

            File keepGemini = new File(geminiDir, "keep.txt");
            File keepExternal = new File(externalDir, "keep.txt");
            Files.write(keepGemini.toPath(), "user-data".getBytes(StandardCharsets.UTF_8));
            Files.write(keepExternal.toPath(), "outside".getBytes(StandardCharsets.UTF_8));

            File agyBin = new File(binDir, "agy");
            Files.write(agyBin.toPath(), "#!/system/bin/sh\n".getBytes(StandardCharsets.UTF_8));
            Files.createSymbolicLink(new File(binDir, "a_link").toPath(), java.nio.file.Paths.get("agy"));
            Files.createSymbolicLink(new File(binDir, "bash").toPath(), java.nio.file.Paths.get("agy"));
            Files.createSymbolicLink(new File(binDir, "sh").toPath(), java.nio.file.Paths.get("agy"));
            Files.createSymbolicLink(new File(binDir, "z_link").toPath(), java.nio.file.Paths.get("agy"));
            Files.createSymbolicLink(new File(binDir, "broken").toPath(), java.nio.file.Paths.get("does_not_exist"));
            Files.createSymbolicLink(new File(binDir, "ext_link").toPath(), externalDir.toPath());
            Files.createSymbolicLink(new File(binDir, "gem_link").toPath(), geminiDir.toPath());

            CoreInstaller.wipeDirectory(filesDir, runtimeDir);
            check("wipeDirectory removed runtime dir with symlinks",
                    !runtimeDir.exists() && !Files.isSymbolicLink(runtimeDir.toPath()));
            check("wipeDirectory preserved .gemini data", keepGemini.isFile());
            check("wipeDirectory preserved external dir via symlink", keepExternal.isFile());

            File stuckDir = new File(filesDir, "stuck_runtime/bin");
            stuckDir.mkdirs();
            Files.createSymbolicLink(new File(stuckDir, "bash").toPath(), java.nio.file.Paths.get("agy"));
            Files.createSymbolicLink(new File(stuckDir, "git").toPath(), java.nio.file.Paths.get("agy"));
            CoreInstaller.wipeDirectory(filesDir, new File(filesDir, "stuck_runtime"));
            check("wipeDirectory removed directory containing only dangling symlinks",
                    !new File(filesDir, "stuck_runtime").exists());

            CoreInstaller.wipeDirectory(filesDir, new File(filesDir, "nonexistent"));
            check("wipeDirectory missing dir is no-op", !new File(filesDir, "nonexistent").exists());

            boolean rejectedGemini = false;
            try {
                CoreInstaller.wipeDirectory(filesDir, geminiDir);
            } catch (java.io.IOException expected) {
                rejectedGemini = true;
            }
            check("wipeDirectory refuses .gemini", rejectedGemini && keepGemini.isFile());

            boolean rejectedExternal = false;
            try {
                CoreInstaller.wipeDirectory(filesDir, externalDir);
            } catch (java.io.IOException expected) {
                rejectedExternal = true;
            }
            check("wipeDirectory refuses outside filesDir", rejectedExternal && keepExternal.isFile());

            boolean rejectedFilesDir = false;
            try {
                CoreInstaller.wipeDirectory(filesDir, filesDir);
            } catch (java.io.IOException expected) {
                rejectedFilesDir = true;
            }
            check("wipeDirectory refuses filesDir root", rejectedFilesDir && filesDir.isDirectory());
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testCoreRuntimeStateCsrfToken() {
        CoreRuntimeState.resetCsrfToken();
        String first = CoreRuntimeState.getOrCreateCsrfToken();
        check("getOrCreateCsrfToken non-empty", first != null && first.length() >= 32);
        String second = CoreRuntimeState.getOrCreateCsrfToken();
        check("getOrCreateCsrfToken returns identical token within session", first.equals(second));

        CoreRuntimeState.resetCsrfToken();
        String rotated = CoreRuntimeState.getOrCreateCsrfToken();
        check("resetCsrfToken rotates to new non-empty token",
                rotated != null && rotated.length() >= 32 && !rotated.equals(first));
        CoreRuntimeState.resetCsrfToken();
    }

    private static final class FakeClock implements WakeLockHolder.Clock {
        long nowMs;

        FakeClock(long start) {
            this.nowMs = start;
        }

        @Override
        public long nowMs() {
            return nowMs;
        }
    }

    private static void testWakeLockHolderLeases() {
        FakeClock clock = new FakeClock(1_000_000L);
        WakeLockHolder holder = new WakeLockHolder(clock);

        check("inactive service never holds", !holder.shouldHold());
        check("clampLeaseMs floor", WakeLockHolder.clampLeaseMs(0L) == WakeLockHolder.MIN_LEASE_MS);
        check("clampLeaseMs ceiling", WakeLockHolder.clampLeaseMs(Long.MAX_VALUE) == WakeLockHolder.MAX_LEASE_MS);

        holder.setServiceActive(null, true);
        check("boot lease holds", holder.shouldHold());
        check("boot lease deadline",
                holder.getLeaseUntilMs() == 1_000_000L + WakeLockHolder.BOOT_LEASE_MS);

        holder.endBootLease(null);
        check("boot lease shrinks to the post-boot grace",
                holder.getLeaseUntilMs() == 1_000_000L + WakeLockHolder.POST_BOOT_GRACE_MS);
        clock.nowMs += WakeLockHolder.POST_BOOT_GRACE_MS + 1L;
        check("grace expiry drops the lock", !holder.shouldHold());
        check("expired lease releases the OS lock", !holder.isHeld());

        holder.acquireRef(null, "gateway");
        holder.acquireRef(null, "gateway");
        check("nested acquireRef counts twice", holder.getRefCount("gateway") == 2);
        check("outstanding ref holds", holder.shouldHold());
        holder.releaseRef("gateway");
        check("first release keeps one ref", holder.getRefCount("gateway") == 1 && holder.shouldHold());
        holder.releaseRef("gateway");
        check("last release clears the ref", holder.getRefCount("gateway") == 0);
        check("refs alone do not extend the lease", !holder.shouldHold());
        holder.releaseRef("gateway");
        check("release without a ref is a no-op", holder.getRefCount("gateway") == 0);

        holder.setTagHeld(null, "agent", true);
        check("tag hold keeps the lock", holder.shouldHold());
        holder.setTagHeld(null, "agent", false);
        check("tag release drops the lock", !holder.shouldHold());

        holder.renewLeaseThrottled(null, WakeLockHolder.ACTIVITY_LEASE_MS, 5_000L);
        long firstRenew = holder.getLeaseUntilMs();
        check("throttled renew extends the lease",
                firstRenew == clock.nowMs + WakeLockHolder.ACTIVITY_LEASE_MS);
        holder.renewLeaseThrottled(null, WakeLockHolder.ACTIVITY_LEASE_MS, 5_000L);
        check("renew inside the throttle window is ignored", holder.getLeaseUntilMs() == firstRenew);
        clock.nowMs += 5_001L;
        holder.renewLeaseThrottled(null, WakeLockHolder.ACTIVITY_LEASE_MS, 5_000L);
        check("renew after the throttle window applies", holder.getLeaseUntilMs() > firstRenew);

        holder.release();
        check("release() clears the service state", !holder.shouldHold());
    }

    private static void testPhase1ProcessDrainAndPowerTimeout() throws Exception {
        long t0 = System.nanoTime();
        String shell = new File("/system/bin/sh").canExecute() ? "/system/bin/sh" : "/bin/sh";
        Process proc = new ProcessBuilder(shell, "-c", "sleep 5").start();
        boolean finished = ProcessUtils.drainAndWait(proc, 150, java.util.concurrent.TimeUnit.MILLISECONDS);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        check("drainAndWait must time out on silent process", !finished);
        check("drainAndWait timeout must return promptly", elapsedMs < 1500L);

        check("PowerHandler <=0 clamps to DEFAULT_TIMEOUT_MS",
                PowerHandler.normalizeTimeoutMs(0L) == PowerHandler.DEFAULT_TIMEOUT_MS);
        check("PowerHandler negative clamps to DEFAULT_TIMEOUT_MS",
                PowerHandler.normalizeTimeoutMs(-5L) == PowerHandler.DEFAULT_TIMEOUT_MS);
        check("PowerHandler >MAX clamps to MAX_TIMEOUT_MS",
                PowerHandler.normalizeTimeoutMs(PowerHandler.MAX_TIMEOUT_MS * 2L) == PowerHandler.MAX_TIMEOUT_MS);
        check("PowerHandler valid timeout preserved",
                PowerHandler.normalizeTimeoutMs(30_000L) == 30_000L);
    }

    private static void testPhase2RuntimeHardening() throws Exception {
        File tmp = createTempTestDir("agy_phase2_");
        try {
            File txt = new File(tmp, "sample.txt");
            check("AtomicFileWriter.writeText returns true", AtomicFileWriter.writeText(txt, "hello\n"));
            checkEquals("AtomicFileWriter.writeText content", "hello\n",
                    new String(Files.readAllBytes(txt.toPath()), StandardCharsets.UTF_8));
            File priv = new File(tmp, "secret.token");
            check("AtomicFileWriter.writePrivateText returns true",
                    AtomicFileWriter.writePrivateText(priv, "tok123\n"));
            check("AtomicFileWriter.writeBytes returns true",
                    AtomicFileWriter.writeBytes(txt, "bytes-ok".getBytes(StandardCharsets.UTF_8)));
            checkEquals("AtomicFileWriter.writeBytes content", "bytes-ok",
                    new String(Files.readAllBytes(txt.toPath()), StandardCharsets.UTF_8));

            check("ExecHandler <=0 clamps to default",
                    ExecHandler.clampTimeoutMs(0L) == ExecHandler.DEFAULT_TIMEOUT_MS);
            check("ExecHandler <MIN clamps to MIN",
                    ExecHandler.clampTimeoutMs(10L) == ExecHandler.MIN_TIMEOUT_MS);
            check("ExecHandler >MAX clamps to MAX",
                    ExecHandler.clampTimeoutMs(ExecHandler.MAX_TIMEOUT_MS * 2L) == ExecHandler.MAX_TIMEOUT_MS);

            String prev = "options timeout:2 attempts:3\nnameserver 9.9.9.9\n";
            checkEquals("NetworkConfigWriter preserves previous valid DNS on empty list", prev,
                    NetworkConfigWriter.resolveResolvContent(Collections.<String>emptyList(), prev));
            String fb = NetworkConfigWriter.resolveResolvContent(Collections.<String>emptyList(), null);
            check("NetworkConfigWriter falls back to 1.1.1.1 when no previous valid DNS",
                    fb.contains("nameserver 1.1.1.1\n"));

            File bigLog = new File(tmp, "core.log");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 2000; i++) {
                sb.append("line-").append(i).append("-padding-0123456789abcdef0123456789abcdef0123456789abcdef\n");
            }
            sb.append("tail-token-secret Bearer abcdef1234567890abcdef\n");
            sb.append("tail-last-line\n");
            Files.write(bigLog.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
            String tail = CoreProcessSupervisor.readTailLines(bigLog, 2, 4096);
            check("readTailLines skips head lines", !tail.contains("line-0-"));
            check("readTailLines redacts tail secrets", !tail.contains("abcdef1234567890abcdef"));
            check("readTailLines keeps final line", tail.contains("tail-last-line"));

            LoopbackSidecarProxy lruProxy = new LoopbackSidecarProxy();
            for (int p = 10001; p <= 10065; p++) {
                lruProxy.fetchUpstream("http://127.0.0.1:" + p + "/?token=t" + p, "GET", null, 45157);
            }
            check("LoopbackSidecarProxy LRU caps tracked ports at 64",
                    lruProxy.getTrackedPortCount() == 64);
        } finally {
            deleteRecursively(tmp);
        }
    }

    private static void testPhase3StartupAndUnpackOptimizations() throws Exception {
        check("RuntimeConfig.httpsPort(null) returns DEFAULT_HTTPS_PORT",
                com.agy.runtime.RuntimeConfig.httpsPort(null) == com.agy.runtime.RuntimeConfig.DEFAULT_HTTPS_PORT);

        check("isSafeRelativeAssetPath accepts bin/agy",
                com.agy.util.AssetUnpacker.isSafeRelativeAssetPath("bin/agy"));
        check("isSafeRelativeAssetPath accepts nested skill path",
                com.agy.util.AssetUnpacker.isSafeRelativeAssetPath("seed/skills/android-device/SKILL.md"));
        check("isSafeRelativeAssetPath rejects empty",
                !com.agy.util.AssetUnpacker.isSafeRelativeAssetPath(""));
        check("isSafeRelativeAssetPath rejects leading slash",
                !com.agy.util.AssetUnpacker.isSafeRelativeAssetPath("/etc/passwd"));
        check("isSafeRelativeAssetPath rejects parent traversal",
                !com.agy.util.AssetUnpacker.isSafeRelativeAssetPath("../escape"));
        check("isSafeRelativeAssetPath rejects embedded traversal",
                !com.agy.util.AssetUnpacker.isSafeRelativeAssetPath("a/../b"));
        check("isSafeRelativeAssetPath rejects backslash",
                !com.agy.util.AssetUnpacker.isSafeRelativeAssetPath("a\\b"));

        File tmp = createTempTestDir("agy_phase3_");
        try {
            File appData = new File(tmp, "appData");
            File configDir = new File(tmp, "config");
            File projects = new File(configDir, "projects");
            appData.mkdirs();
            projects.mkdirs();
            new File(configDir, "skills").mkdirs();
            new File(configDir, "plugins/github").mkdirs();

            String ver0 = "100:2.11.0:env0";
            check("isSeedUpToDate false when marker missing",
                    !com.agy.runtime.OnboardingSeeder.isSeedUpToDate(appData, configDir, projects, ver0));

            AtomicFileWriter.writeText(new File(appData, ".agy-seed-ver"), ver0 + "\n");
            AtomicFileWriter.writeText(new File(appData, "jetski_state.pbtxt"), "x");
            AtomicFileWriter.writeText(new File(appData, "antigravity_state.pbtxt"), "x");
            AtomicFileWriter.writeText(new File(appData, "mcp_config.json"), "{}");
            AtomicFileWriter.writeText(new File(configDir, "AGENTS.md"), "#");
            AtomicFileWriter.writeText(new File(configDir, "mcp_config.json"), "{}");
            check("isSeedUpToDate false when outside-of-project.json missing",
                    !com.agy.runtime.OnboardingSeeder.isSeedUpToDate(appData, configDir, projects, ver0));

            AtomicFileWriter.writeText(new File(projects, "outside-of-project.json"), "{}\n");
            check("isSeedUpToDate true when all files and marker match",
                    com.agy.runtime.OnboardingSeeder.isSeedUpToDate(appData, configDir, projects, ver0));
            check("isSeedUpToDate false when env version changes",
                    !com.agy.runtime.OnboardingSeeder.isSeedUpToDate(appData, configDir, projects, "100:2.11.0:env1"));

            File swarmDir = new File(tmp, "swarm");
            File appJs = new File(swarmDir, "sidecars/swarm_board/app.js");
            appJs.getParentFile().mkdirs();
            AtomicFileWriter.writeText(appJs, "// js\n");
            check("isOverlayUpToDate false when marker missing",
                    !com.agy.runtime.CoreInstaller.isOverlayUpToDate(swarmDir, "100:2.11.0"));

            File overlayMarker = new File(swarmDir, ".agy-overlay-ver");
            AtomicFileWriter.writeText(overlayMarker, "100:2.11.0\n");
            check("isOverlayUpToDate true when marker and sentinel match",
                    com.agy.runtime.CoreInstaller.isOverlayUpToDate(swarmDir, "100:2.11.0"));
            check("isOverlayUpToDate false on version mismatch",
                    !com.agy.runtime.CoreInstaller.isOverlayUpToDate(swarmDir, "101:2.11.0"));

            appJs.setLastModified(overlayMarker.lastModified() + 5000L);
            check("isOverlayUpToDate false when app.js is newer than marker",
                    !com.agy.runtime.CoreInstaller.isOverlayUpToDate(swarmDir, "100:2.11.0"));
        } finally {
            deleteRecursively(tmp);
        }
    }

    private static void testPhase4EnvAgySync() throws Exception {
        File tmp = createTempTestDir("agy_phase4_");
        try {
            File src = new File(tmp, "runtime/bin/agy");
            File dst = new File(tmp, "usr/bin/agy");
            src.getParentFile().mkdirs();
            Files.write(src.toPath(), "elf-v1".getBytes(StandardCharsets.UTF_8));
            check("syncBinaryFile copies missing dst and returns true",
                    com.agy.install.EnvInstaller.syncBinaryFile(src, dst));
            checkEquals("syncBinaryFile dst content v1", "elf-v1",
                    new String(Files.readAllBytes(dst.toPath()), StandardCharsets.UTF_8));
            check("syncBinaryFile skips identical dst and returns false",
                    !com.agy.install.EnvInstaller.syncBinaryFile(src, dst));
            Files.write(src.toPath(), "elf-v2-longer".getBytes(StandardCharsets.UTF_8));
            check("syncBinaryFile updates changed src and returns true",
                    com.agy.install.EnvInstaller.syncBinaryFile(src, dst));
            checkEquals("syncBinaryFile dst content v2", "elf-v2-longer",
                    new String(Files.readAllBytes(dst.toPath()), StandardCharsets.UTF_8));
        } finally {
            deleteRecursively(tmp);
        }
    }

    private static void testCoreIdleShutdownPolicyAndController() throws Exception {
        check("normalizeIdleTimeoutMs <=0 disables",
                com.agy.core.CoreIdlePolicy.normalizeIdleTimeoutMs(0L) == 0L);
        check("normalizeIdleTimeoutMs negative disables",
                com.agy.core.CoreIdlePolicy.normalizeIdleTimeoutMs(-100L) == 0L);
        check("normalizeIdleTimeoutMs clamps min",
                com.agy.core.CoreIdlePolicy.normalizeIdleTimeoutMs(5_000L) == com.agy.core.CoreIdlePolicy.MIN_IDLE_TIMEOUT_MS);
        check("normalizeIdleTimeoutMs clamps max",
                com.agy.core.CoreIdlePolicy.normalizeIdleTimeoutMs(999_999_999L) == com.agy.core.CoreIdlePolicy.MAX_IDLE_TIMEOUT_MS);
        check("normalizeIdleTimeoutMs preserves valid",
                com.agy.core.CoreIdlePolicy.normalizeIdleTimeoutMs(300_000L) == 300_000L);

        check("hasActiveTrajectoriesJson fail-closed on null",
                com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson(null));
        check("hasActiveTrajectoriesJson fail-closed on malformed",
                com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson("{bad"));
        check("hasActiveTrajectoriesJson fail-closed on error field",
                com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson("{\"error\":\"boom\"}"));
        check("hasActiveTrajectoriesJson empty object is idle",
                !com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson("{}"));
        check("hasActiveTrajectoriesJson all idle",
                !com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson(
                        "{\"trajectorySummaries\":{\"a\":{\"status\":\"CASCADE_RUN_STATUS_IDLE\"}}}"));
        check("hasActiveTrajectoriesJson detects RUNNING",
                com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson(
                        "{\"trajectorySummaries\":{\"a\":{\"status\":\"CASCADE_RUN_STATUS_RUNNING\"}}}"));
        check("hasActiveTrajectoriesJson detects numeric BUSY",
                com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson(
                        "{\"trajectorySummaries\":{\"a\":{\"status\":4}}}"));
        check("hasActiveTrajectoriesJson detects notFullyIdle",
                com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson(
                        "{\"trajectorySummaries\":{\"a\":{\"status\":\"CASCADE_RUN_STATUS_IDLE\",\"notFullyIdle\":true}}}"));
        check("hasActiveTrajectoriesJson detects waitingSteps",
                com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson(
                        "{\"trajectorySummaries\":{\"a\":{\"status\":\"CASCADE_RUN_STATUS_IDLE\",\"waitingSteps\":[{\"id\":\"1\"}]}}}"));
        check("hasActiveTrajectoriesJson ignores killed",
                !com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson(
                        "{\"trajectorySummaries\":{\"a\":{\"status\":\"CASCADE_RUN_STATUS_RUNNING\",\"killed\":true}}}"));

        File tmp = createTempTestDir("agy_idle_");
        try {
            check("hasBlockingDaemonTasks false when missing",
                    !com.agy.core.CoreIdlePolicy.hasBlockingDaemonTasks(tmp, 2_000_000_000L));
            File daemonDir = new File(tmp, ".gemini/antigravity-app/daemon");
            daemonDir.mkdirs();
            File tasksFile = new File(daemonDir, "tasks.json");

            Files.write(tasksFile.toPath(), "[{\"id\":\"w1\",\"enabled\":true,\"trigger\":{\"type\":\"webhook\"}}]".getBytes(StandardCharsets.UTF_8));
            long postGraceNow = tasksFile.lastModified() + 120_000L;
            check("hasBlockingDaemonTasks true for enabled webhook",
                    com.agy.core.CoreIdlePolicy.hasBlockingDaemonTasks(tmp, postGraceNow));

            Files.write(tasksFile.toPath(), "[{\"id\":\"w1\",\"enabled\":false,\"trigger\":{\"type\":\"webhook\"}}]".getBytes(StandardCharsets.UTF_8));
            postGraceNow = tasksFile.lastModified() + 120_000L;
            check("hasBlockingDaemonTasks false for disabled webhook",
                    !com.agy.core.CoreIdlePolicy.hasBlockingDaemonTasks(tmp, postGraceNow));

            long farSec = (postGraceNow + 600_000L) / 1000L;
            Files.write(tasksFile.toPath(), ("[{\"id\":\"d1\",\"enabled\":true,\"trigger\":{\"type\":\"once\",\"run_at\":" + farSec + "}}]").getBytes(StandardCharsets.UTF_8));
            postGraceNow = tasksFile.lastModified() + 120_000L;
            farSec = (postGraceNow + 600_000L) / 1000L;
            Files.write(tasksFile.toPath(), ("[{\"id\":\"d1\",\"enabled\":true,\"trigger\":{\"type\":\"once\",\"run_at\":" + farSec + "}}]").getBytes(StandardCharsets.UTF_8));
            postGraceNow = tasksFile.lastModified() + 120_000L;
            check("hasBlockingDaemonTasks false for far once task",
                    !com.agy.core.CoreIdlePolicy.hasBlockingDaemonTasks(tmp, postGraceNow));
            check("hasBlockingDaemonTasks true during recent edit grace",
                    com.agy.core.CoreIdlePolicy.hasBlockingDaemonTasks(tmp, tasksFile.lastModified() + 5_000L));

            long soonSec = (postGraceNow + 20_000L) / 1000L;
            Files.write(tasksFile.toPath(), ("[{\"id\":\"d2\",\"enabled\":true,\"trigger\":{\"type\":\"once\",\"run_at\":" + soonSec + "}}]").getBytes(StandardCharsets.UTF_8));
            postGraceNow = tasksFile.lastModified() + 120_000L;
            soonSec = (postGraceNow + 20_000L) / 1000L;
            Files.write(tasksFile.toPath(), ("[{\"id\":\"d2\",\"enabled\":true,\"trigger\":{\"type\":\"once\",\"run_at\":" + soonSec + "}}]").getBytes(StandardCharsets.UTF_8));
            postGraceNow = tasksFile.lastModified() + 120_000L;
            check("hasBlockingDaemonTasks true for imminent once task",
                    com.agy.core.CoreIdlePolicy.hasBlockingDaemonTasks(tmp, postGraceNow));

            Files.write(tasksFile.toPath(), "{corrupt".getBytes(StandardCharsets.UTF_8));
            check("hasBlockingDaemonTasks fail-closed on corrupt json",
                    com.agy.core.CoreIdlePolicy.hasBlockingDaemonTasks(tmp, tasksFile.lastModified() + 120_000L));
        } finally {
            deleteRecursively(tmp);
        }

        final long[] fakeNow = new long[]{1_000_000L};
        final com.agy.core.CoreIdleController ctrl = new com.agy.core.CoreIdleController(
                new com.agy.core.CoreIdleController.Clock() {
                    @Override
                    public long nowMs() {
                        return fakeNow[0];
                    }
                });
        final boolean[] localBusy = new boolean[]{false};
        final boolean[] offThreadBusy = new boolean[]{false};
        final Runnable[] midProbeAction = new Runnable[]{null};
        final int[] stopCalls = new int[]{0};

        com.agy.core.CoreIdleController.Host host = new com.agy.core.CoreIdleController.Host() {
            @Override
            public boolean isLocalSubsystemBusy() {
                return localBusy[0];
            }

            @Override
            public boolean checkOffThreadBusy() {
                if (midProbeAction[0] != null) {
                    Runnable r = midProbeAction[0];
                    midProbeAction[0] = null;
                    r.run();
                }
                return offThreadBusy[0];
            }

            @Override
            public void requestIdleStop() {
                stopCalls[0]++;
            }
        };

        ctrl.attachService(host, 120_000L);
        ctrl.setUiForeground(true);
        fakeNow[0] += 200_000L;
        check("controller does not stop while UI foreground", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);

        ctrl.setUiForeground(false);
        ctrl.setNativeAgentActive(true);
        fakeNow[0] += 200_000L;
        check("controller does not stop while native agent active", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);

        ctrl.setNativeAgentActive(false);
        ctrl.setJsAgentActive(true);
        fakeNow[0] += 200_000L;
        check("controller does not stop while JS agent active", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);

        ctrl.setJsAgentActive(false);
        ctrl.onGatewayRequestStart();
        fakeNow[0] += 200_000L;
        check("controller does not stop while gateway RPC active", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);
        ctrl.onGatewayRequestEnd();

        localBusy[0] = true;
        fakeNow[0] += 200_000L;
        check("controller does not stop while local subsystem busy", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);
        localBusy[0] = false;

        offThreadBusy[0] = true;
        fakeNow[0] += 200_000L;
        check("controller does not stop while off-thread busy", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);
        offThreadBusy[0] = false;
        check("off-thread busy resets idle window", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);

        ctrl.noteDaemonWakeup();
        fakeNow[0] += 60_000L;
        check("daemon wakeup grace blocks early stop", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);

        fakeNow[0] += 70_000L;
        midProbeAction[0] = new Runnable() {
            @Override
            public void run() {
                ctrl.noteActivity("mid_probe_race");
            }
        };
        check("mid-probe activity aborts stop", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);

        fakeNow[0] += 125_000L;
        check("complete idle fires stop once", ctrl.evaluateTickSyncForTest() && stopCalls[0] == 1);

        ctrl.onTimeoutSettingChanged(0L);
        fakeNow[0] += 200_000L;
        check("timeout=0 disables stop", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 1);
        ctrl.detachService(host);
    }

    private static void testMultiProcessCoreIpcAndReclaim() throws Exception {
        File tmp = createTempTestDir("agy_multiprocess_test");
        try {
            File prefsFile = new File(tmp, "core_prefs.json");
            com.agy.core.CorePrefsStore.putLong(prefsFile, "idle_ms", 120_000L);
            check("CorePrefsStore.hasKey long", com.agy.core.CorePrefsStore.hasKey(prefsFile, "idle_ms"));
            check("CorePrefsStore.getLong",
                    com.agy.core.CorePrefsStore.getLong(prefsFile, "idle_ms", -1L) == 120_000L);
            com.agy.core.CorePrefsStore.putBoolean(prefsFile, "keep_alive", true);
            check("CorePrefsStore.getBoolean",
                    com.agy.core.CorePrefsStore.getBoolean(prefsFile, "keep_alive", false));

            long now = System.currentTimeMillis();
            com.agy.core.CorePrefsStore.putFinishedTimestamp(prefsFile, "conv-old", now - 20_000L, 5_000L, 2);
            com.agy.core.CorePrefsStore.putFinishedTimestamp(prefsFile, "conv-1", now - 1_000L, 5_000L, 2);
            com.agy.core.CorePrefsStore.putFinishedTimestamp(prefsFile, "conv-2", now, 5_000L, 2);
            check("CorePrefsStore prunes expired finished timestamp",
                    com.agy.core.CorePrefsStore.getFinishedTimestamp(prefsFile, "conv-old") == 0L);
            check("CorePrefsStore retains active finished timestamp",
                    com.agy.core.CorePrefsStore.getFinishedTimestamp(prefsFile, "conv-2") == now);
            com.agy.core.CorePrefsStore.removeFinishedTimestamp(prefsFile, "conv-1");
            check("CorePrefsStore removes finished timestamp",
                    com.agy.core.CorePrefsStore.getFinishedTimestamp(prefsFile, "conv-1") == 0L);

            // External file update invalidates CorePrefsStore snapshot cache.
            com.agy.util.AtomicFileWriter.writePrivateText(prefsFile, "{\"idle_ms\":240000,\"ext_flag\":true}\n");
            check("CorePrefsStore invalidates cache on external write",
                    Long.valueOf(240_000L).equals(com.agy.core.CorePrefsStore.getOptionalLong(prefsFile, "idle_ms"))
                            && Boolean.TRUE.equals(com.agy.core.CorePrefsStore.getOptionalBoolean(prefsFile, "ext_flag")));

            check("AdaptiveFrameRateController agentStreaming=60Hz",
                    com.agy.ui.AdaptiveFrameRateController.computeTargetFrameRate(false, false, true, 0) == 60f
                            && com.agy.ui.AdaptiveFrameRateController.computeTargetFrameRate(false, false, false, 0) == 20f);
            check("AdaptiveFrameRateController webScrolling & headroom",
                    com.agy.ui.AdaptiveFrameRateController.computeTargetFrameRate(false, false, true, false, 0, 0.5f) == 0f
                            && com.agy.ui.AdaptiveFrameRateController.computeTargetFrameRate(false, false, true, false, 0, 0.90f) == 60f
                            && com.agy.ui.AdaptiveFrameRateController.computeTargetFrameRate(false, false, false, true, 0, 0.5f) == 60f);
            check("AdaptiveFrameRateController agentStreaming never returns 0f",
                    com.agy.ui.AdaptiveFrameRateController.computeTargetFrameRate(false, false, false, true, 0, 0f) != 0f
                            && com.agy.ui.AdaptiveFrameRateController.computeTargetFrameRate(false, false, false, true, 0, 0.5f) != 0f
                            && com.agy.ui.AdaptiveFrameRateController.computeTargetFrameRate(false, false, false, true, 0, 0.8f) != 0f);

            com.agy.core.CoreRuntimeState.resetCsrfToken();
            String seeded = com.agy.core.CoreRuntimeState.adoptSeedCsrfToken("seed-csrf-token-123");
            checkEquals("adoptSeedCsrfToken adopts seed", "seed-csrf-token-123", seeded);
            checkEquals("getOrCreateCsrfToken returns adopted seed",
                    "seed-csrf-token-123", com.agy.core.CoreRuntimeState.getOrCreateCsrfToken());
            com.agy.core.CoreRuntimeState.applyIpcSnapshot(
                    "https://127.0.0.1:41234", 41234, "ipc-csrf-456", 4242, "", false, 3, true, false);
            checkEquals("applyIpcSnapshot updates serverUrl",
                    "https://127.0.0.1:41234", com.agy.core.CoreRuntimeState.serverUrl);
            check("applyIpcSnapshot updates httpsPort and corePid",
                    com.agy.core.CoreRuntimeState.httpsPort == 41234
                            && com.agy.core.CoreRuntimeState.corePid == 4242
                            && com.agy.core.CoreRuntimeState.readyGeneration == 3);
            com.agy.core.CoreRuntimeState.resetForRestart();
            check("resetForRestart clears mirrored state and csrfToken",
                    com.agy.core.CoreRuntimeState.serverUrl == null
                            && com.agy.core.CoreRuntimeState.corePid == -1
                            && !com.agy.core.CoreRuntimeState.restarting
                            && !com.agy.core.CoreRuntimeState.serviceActive
                            && com.agy.core.CoreRuntimeState.csrfToken == null);

            com.agy.core.CoreIpc.DiskCoreState diskState = com.agy.core.CoreIpc.parseCoreStateJson(
                    "{\"ready\":true,\"https_port\":42100,\"csrf_token\":\"tok-abc\","
                            + "\"base_url\":\"https://127.0.0.1:42100\",\"gateway_port\":45158,\"pid\":9001}");
            check("CoreIpc.parseCoreStateJson parses fields",
                    diskState != null && diskState.ready && diskState.httpsPort == 42100
                            && "tok-abc".equals(diskState.csrfToken)
                            && diskState.gatewayPort == 45158 && diskState.pid == 9001);
            com.agy.core.CoreIpc.recordUiFinished("conv-ui", true);
            check("CoreIpc.wasUiRecentlyFinished true within window",
                    com.agy.core.CoreIpc.wasUiRecentlyFinished("conv-ui", System.currentTimeMillis(), 10_000L));
            com.agy.core.CoreIpc.recordUiFinished("conv-ui", false);
            check("CoreIpc.wasUiRecentlyFinished false after clear",
                    !com.agy.core.CoreIpc.wasUiRecentlyFinished("conv-ui", System.currentTimeMillis(), 10_000L));

            check("UiReclaimPolicy.normalizeTimeoutMs <= 0 disables",
                    com.agy.ui.lifecycle.UiReclaimPolicy.normalizeTimeoutMs(0L) == 0L);
            check("UiReclaimPolicy.normalizeTimeoutMs clamps min",
                    com.agy.ui.lifecycle.UiReclaimPolicy.normalizeTimeoutMs(5_000L)
                            == com.agy.ui.lifecycle.UiReclaimPolicy.MIN_RECLAIM_TIMEOUT_MS);
            check("UiReclaimPolicy.normalizeTimeoutMs clamps max",
                    com.agy.ui.lifecycle.UiReclaimPolicy.normalizeTimeoutMs(9_999_999L)
                            == com.agy.ui.lifecycle.UiReclaimPolicy.MAX_RECLAIM_TIMEOUT_MS);
            check("UiReclaimPolicy.shouldReclaimUi true when backgrounded and enabled",
                    com.agy.ui.lifecycle.UiReclaimPolicy.shouldReclaimUi(false, false, false, false, 180_000L));
            check("UiReclaimPolicy.shouldReclaimUi false when resumed or keepAlive or disabled",
                    !com.agy.ui.lifecycle.UiReclaimPolicy.shouldReclaimUi(true, false, false, false, 180_000L)
                            && !com.agy.ui.lifecycle.UiReclaimPolicy.shouldReclaimUi(false, false, true, false, 180_000L)
                            && !com.agy.ui.lifecycle.UiReclaimPolicy.shouldReclaimUi(false, false, false, false, 0L));
            check("UiReclaimPolicy.isProcessCachedForReclaim requires cached importance",
                    !com.agy.ui.lifecycle.UiReclaimPolicy.isProcessCachedForReclaim(100)
                            && !com.agy.ui.lifecycle.UiReclaimPolicy.isProcessCachedForReclaim(200)
                            && com.agy.ui.lifecycle.UiReclaimPolicy.isProcessCachedForReclaim(400));
            check("UiReclaimPolicy.shouldReclaimUi 7-arg requires !activityStarted and processCached",
                    com.agy.ui.lifecycle.UiReclaimPolicy.shouldReclaimUi(
                            false, false, false, false, false, 180_000L, true)
                            && !com.agy.ui.lifecycle.UiReclaimPolicy.shouldReclaimUi(
                                    false, true, false, false, false, 180_000L, true)
                            && !com.agy.ui.lifecycle.UiReclaimPolicy.shouldReclaimUi(
                                    false, false, false, false, false, 180_000L, false));
            check("UiReclaimPolicy.defaultTimeoutForRamBytes scales by RAM tier",
                    com.agy.ui.lifecycle.UiReclaimPolicy.defaultTimeoutForRamBytes(0L) == 60_000L
                            && com.agy.ui.lifecycle.UiReclaimPolicy.defaultTimeoutForRamBytes(4L * 1024L * 1024L * 1024L) == 60_000L
                            && com.agy.ui.lifecycle.UiReclaimPolicy.defaultTimeoutForRamBytes(8L * 1024L * 1024L * 1024L) == 60_000L
                            && com.agy.ui.lifecycle.UiReclaimPolicy.defaultTimeoutForRamBytes(10L * 1024L * 1024L * 1024L) == 120_000L
                            && com.agy.ui.lifecycle.UiReclaimPolicy.defaultTimeoutForRamBytes(12L * 1024L * 1024L * 1024L) == 120_000L);

            File tokenFile = new File(tmp, "oauth_token.json");
            File vaultFile = new File(tmp, "account_vault.json");
            java.nio.file.Files.write(tokenFile.toPath(),
                    "{\"token\":{\"access_token\":\"tok-1\",\"refresh_token\":\"ref-1\"}}"
                            .getBytes(StandardCharsets.UTF_8));
            com.agy.oauth.AccountVaultStore.syncCurrentAccount(
                    tokenFile, vaultFile, "{\"email\":\"dev@example.com\",\"name\":\"Dev\"}");
            String accountsJson = com.agy.oauth.AccountVaultStore.listAccountsJson(tokenFile, vaultFile);
            check("AccountVaultStore file-locked sync and list",
                    accountsJson.contains("dev@example.com") && new File(tmp, "account_vault.json.lock").exists());
        } finally {
            deleteRecursively(tmp);
        }
    }
}

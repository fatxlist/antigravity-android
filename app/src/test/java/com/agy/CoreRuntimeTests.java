package com.agy;

import com.agy.core.CoreEnvironment;
import com.agy.core.CoreEventWatcher;
import com.agy.core.CoreLogWriter;
import com.agy.core.CoreServerService;
import com.agy.gateway.handlers.DoctorHandler;
import com.agy.log.CommandHistory;
import com.agy.log.CommandRecord;
import com.agy.log.LogRingBuffer;
import com.agy.net.DnsCollector;
import com.agy.runtime.NetworkConfigWriter;
import com.agy.runtime.OnboardingSeeder;
import com.agy.runtime.RuntimeManager;
import com.agy.install.BootstrapExtractor;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import static com.agy.TestSupport.*;

/** Pure JVM unit tests (CoreRuntimeTests). */
final class CoreRuntimeTests {

    private CoreRuntimeTests() {
    }

    static void runAll() throws Exception {
        testOnboardingSeederUuid();
        testCoreEventWatcherFatalFilter();
        testCoreServerDaemonEnv();
        testDoctorDaemonPidCheck();
        testDoctorTerminalAndGithubMcpMigration();
        testCoreEnvironmentMobileGoTuning();
        testRuntimeManagerCpuFeatures();
        testCoreEnvironmentCpuAndSidecars();
        testCoreLogWriterRotation();
        testCommandHistoryAndLogRingBuffer();
        testVpnSafeDnsAndNetworkWriter();
        testManagedDocRefreshAndBootstrapCleanup();
        testCoreEnvironmentSigillFallback();
    }

    private static void testOnboardingSeederUuid() {
        String tpl = OnboardingSeeder.TEMPLATE_INSTALL_UUID;
        String sample = "agent_onboarding_completed: true\ninstallation_uuid: \"" + tpl + "\"\nother: 1\n";
        String unique = "11111111-2222-4333-8444-555555555555";
        String out = OnboardingSeeder.replaceTemplateUuid(sample, unique);
        check("template uuid replaced", !out.contains(tpl) && out.contains("installation_uuid: \"" + unique + "\""));
        check("unrelated content preserved", out.contains("agent_onboarding_completed: true") && out.contains("other: 1"));
        String custom = "installation_uuid: \"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\"\n";
        checkEquals("already-unique uuid untouched", custom, OnboardingSeeder.replaceTemplateUuid(custom, unique));
    }

    private static void testCoreEventWatcherFatalFilter() {
        check("ignore lse_compat INIT SIGILL handler line",
                !CoreEventWatcher.isFatalErrorLine("[lse_compat] INIT: installing kernel SIGILL handler"));
        check("ignore timestamped lse_compat INIT line",
                !CoreEventWatcher.isFatalErrorLine("2026/11/26 [lse_compat] INIT: installing kernel SIGILL handler"));
        check("ignore lse_compat SUCCESS SIGILL handler line",
                !CoreEventWatcher.isFatalErrorLine("[lse_compat] SUCCESS: SIGILL handler active in Linux kernel"));
        check("flag lse_compat FATAL unhandled SIGILL",
                CoreEventWatcher.isFatalErrorLine("[lse_compat] FATAL: unhandled SIGILL at PC=0x1234"));
        check("flag lse_compat ERROR raw_rt_sigaction",
                CoreEventWatcher.isFatalErrorLine("[lse_compat] ERROR: raw_rt_sigaction failed with code: -22"));
        check("flag panic line",
                CoreEventWatcher.isFatalErrorLine("panic: runtime error: invalid memory address"));
        check("flag fatal error line",
                CoreEventWatcher.isFatalErrorLine("fatal error: all goroutines are asleep - deadlock!"));
        check("flag SIGSEGV crash line",
                CoreEventWatcher.isFatalErrorLine("SIGSEGV: segmentation violation"));
        check("flag bare SIGILL crash line",
                CoreEventWatcher.isFatalErrorLine("Program received signal SIGILL at 0xdeadbeef"));
        check("ignore null or empty",
                !CoreEventWatcher.isFatalErrorLine(null) && !CoreEventWatcher.isFatalErrorLine(""));
    }

    private static void testCoreServerDaemonEnv() throws Exception {
        File tmpFiles = createTempTestDir("agy_daemon_env_test_");
        try {
            File usrBin = new File(tmpFiles, "usr/bin");
            File usrLib = new File(tmpFiles, "usr/lib");
            File tlsDir = new File(tmpFiles, "usr/etc/tls");
            usrBin.mkdirs();
            usrLib.mkdirs();
            tlsDir.mkdirs();

            File preload = new File(usrLib, "libtermux-exec.so");
            preload.createNewFile();
            File cert = new File(tlsDir, "cert.pem");
            cert.createNewFile();
            File py = new File(usrBin, "python3");
            py.createNewFile();
            py.setExecutable(true, false);

            ProcessBuilder pb = new ProcessBuilder(CoreServerService.buildDaemonCommand(tmpFiles, "start"));
            CoreServerService.configureDaemonProcess(pb, tmpFiles, "com.agy.dev", 45161);
            Map<String, String> env = pb.environment();

            checkEquals("daemon command uses python3 when executable", py.getAbsolutePath(), pb.command().get(0));
            checkEquals("daemon command targets agy-daemon", new File(usrBin, "agy-daemon").getAbsolutePath(), pb.command().get(1));
            checkEquals("daemon action preserved", "start", pb.command().get(2));
            checkEquals("daemon HOME set", tmpFiles.getAbsolutePath(), env.get("HOME"));
            checkEquals("daemon PREFIX set", new File(tmpFiles, "usr").getAbsolutePath(), env.get("PREFIX"));
            checkEquals("daemon TMPDIR set", new File(tmpFiles, "usr/tmp").getAbsolutePath(), env.get("TMPDIR"));
            check("daemon TMPDIR created", new File(tmpFiles, "usr/tmp").isDirectory());
            check("daemon PATH prefixed with usr/bin", env.get("PATH").startsWith(usrBin.getAbsolutePath()));
            check("daemon LD_LIBRARY_PATH includes usr/lib", env.get("LD_LIBRARY_PATH").contains(usrLib.getAbsolutePath()));
            checkEquals("daemon LD_PRELOAD set", preload.getAbsolutePath(), env.get("LD_PRELOAD"));
            checkEquals("daemon SSL_CERT_FILE set", cert.getAbsolutePath(), env.get("SSL_CERT_FILE"));
            checkEquals("daemon AGY_APPLICATION_ID set", "com.agy.dev", env.get("AGY_APPLICATION_ID"));
            checkEquals("daemon AGY_GATEWAY_PORT set", "45161", env.get("AGY_GATEWAY_PORT"));

            File agyBin = new File(usrBin, "agy");
            agyBin.createNewFile();
            agyBin.setExecutable(true, false);
            String[] nativeCmd = CoreServerService.buildDaemonCommand(tmpFiles, "start");
            checkEquals("daemon prefers native agy when executable", agyBin.getAbsolutePath(), nativeCmd[0]);
            checkEquals("daemon subcommand passed to agy", "daemon", nativeCmd[1]);
            checkEquals("daemon action passed to agy", "start", nativeCmd[2]);
        } finally {
            deleteRecursively(tmpFiles);
        }
    }

    private static void testDoctorDaemonPidCheck() throws Exception {
        File tmp = createTempTestDir("agy_doc_pid_test_");
        try {
            File pidFile = new File(tmp, "daemon.pid");
            File procRoot = new File(tmp, "proc");
            check("missing pidFile yields -1", DoctorHandler.readLiveDaemonPid(pidFile, procRoot) == -1L);

            File proc4321 = new File(procRoot, "4321");
            proc4321.mkdirs();
            Files.write(pidFile.toPath(), "4321\n".getBytes("UTF-8"));
            Files.write(new File(proc4321, "cmdline").toPath(),
                    "python3\0/usr/bin/agy-daemon\0start\0".getBytes("UTF-8"));
            check("live agy-daemon pid detected", DoctorHandler.readLiveDaemonPid(pidFile, procRoot) == 4321L);

            File proc4322 = new File(procRoot, "4322");
            proc4322.mkdirs();
            Files.write(pidFile.toPath(), "{\"pid\":4322}".getBytes("UTF-8"));
            Files.write(new File(proc4322, "cmdline").toPath(),
                    "python3\0/usr/bin/agy-daemon\0".getBytes("UTF-8"));
            check("live JSON agy-daemon pid detected", DoctorHandler.readLiveDaemonPid(pidFile, procRoot) == 4322L);

            File proc4323 = new File(procRoot, "4323");
            proc4323.mkdirs();
            Files.write(pidFile.toPath(), "4323\n".getBytes("UTF-8"));
            Files.write(new File(proc4323, "cmdline").toPath(),
                    "sleep\00060\0".getBytes("UTF-8"));
            check("non-daemon process cmdline rejected", DoctorHandler.readLiveDaemonPid(pidFile, procRoot) == -1L);
        } finally {
            deleteRecursively(tmp);
        }
    }

    private static void testDoctorTerminalAndGithubMcpMigration() throws Exception {
        File tmp = createTempTestDir("agy_doc_mcp_test_");
        try {
            File rtBash = new File(tmp, "rt/bash");
            File pfxBash = new File(tmp, "pfx/bash");
            File ptmx = new File(tmp, "ptmx");
            rtBash.getParentFile().mkdirs();
            pfxBash.getParentFile().mkdirs();

            checkEquals("missing both shells -> error_no_shell", "error_no_shell",
                    DoctorHandler.probeTerminalShell(rtBash, pfxBash, ptmx));

            Files.write(rtBash.toPath(), "#!/system/bin/sh\n".getBytes(StandardCharsets.UTF_8));
            checkEquals("missing prefix bash -> warn_fallback_sh", "warn_fallback_sh",
                    DoctorHandler.probeTerminalShell(rtBash, pfxBash, ptmx));

            Files.write(pfxBash.toPath(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
            checkEquals("missing ptmx -> warn_ptmx", "warn_ptmx",
                    DoctorHandler.probeTerminalShell(rtBash, pfxBash, ptmx));

            Files.write(ptmx.toPath(), new byte[0]);
            checkEquals("all present -> ok", "ok",
                    DoctorHandler.probeTerminalShell(rtBash, pfxBash, ptmx));

            File freshCfg = new File(tmp, "fresh/mcp_config.json");
            OnboardingSeeder.mergeBundledMcpServers(freshCfg, "/rt/android", "/rt/browser", "/rt/github",
                    "/home", "/pfx", "/rt");
            JSONObject freshServers = new JSONObject(new String(Files.readAllBytes(freshCfg.toPath()), StandardCharsets.UTF_8))
                    .getJSONObject("mcpServers");
            check("fresh config seeds android-device", freshServers.has("android-device"));
            check("fresh config seeds chrome_devtools", freshServers.has("chrome_devtools"));
            checkEquals("fresh config seeds github command", "/rt/github",
                    freshServers.getJSONObject("github").optString("command"));
            check("fresh config seeds empty github args",
                    freshServers.getJSONObject("github").getJSONArray("args").length() == 0);

            File dockerCfg = new File(tmp, "docker/mcp_config.json");
            dockerCfg.getParentFile().mkdirs();
            JSONObject dockerRoot = new JSONObject().put("mcpServers", new JSONObject()
                    .put("github", new JSONObject()
                            .put("command", "docker")
                            .put("args", new JSONArray().put("run").put("-i").put("ghcr.io/github/github-mcp-server"))));
            Files.write(dockerCfg.toPath(), dockerRoot.toString().getBytes(StandardCharsets.UTF_8));
            OnboardingSeeder.mergeBundledMcpServers(dockerCfg, "/rt/android", "/rt/browser", "/rt/github",
                    "/home", "/pfx", "/rt");
            JSONObject migrated = new JSONObject(new String(Files.readAllBytes(dockerCfg.toPath()), StandardCharsets.UTF_8))
                    .getJSONObject("mcpServers").getJSONObject("github");
            checkEquals("docker github migrates command", "/rt/github", migrated.optString("command"));
            check("docker github clears args", migrated.getJSONArray("args").length() == 0);

            File customCfg = new File(tmp, "custom/mcp_config.json");
            customCfg.getParentFile().mkdirs();
            JSONObject customRoot = new JSONObject().put("mcpServers", new JSONObject()
                    .put("github", new JSONObject()
                            .put("command", "/opt/custom/github-mcp")
                            .put("args", new JSONArray().put("--stdio"))));
            Files.write(customCfg.toPath(), customRoot.toString().getBytes(StandardCharsets.UTF_8));
            OnboardingSeeder.mergeBundledMcpServers(customCfg, "/rt/android", "/rt/browser", "/rt/github",
                    "/home", "/pfx", "/rt");
            JSONObject customAfter = new JSONObject(new String(Files.readAllBytes(customCfg.toPath()), StandardCharsets.UTF_8))
                    .getJSONObject("mcpServers").getJSONObject("github");
            checkEquals("custom github command preserved", "/opt/custom/github-mcp", customAfter.optString("command"));
            checkEquals("custom github args preserved", "--stdio", customAfter.getJSONArray("args").optString(0));
        } finally {
            deleteRecursively(tmp);
        }
    }

    private static void testCoreEnvironmentMobileGoTuning() {
        check("mem limit default 0", CoreEnvironment.computeGoMemLimitMiB(0L) == 288L);
        check("mem limit default negative", CoreEnvironment.computeGoMemLimitMiB(-1024L) == 288L);
        check("mem limit floor 1GiB", CoreEnvironment.computeGoMemLimitMiB(1024L * 1024L * 1024L) == 224L);
        check("mem limit slice 4GiB", CoreEnvironment.computeGoMemLimitMiB(4L * 1024L * 1024L * 1024L) == 224L);
        check("mem limit 8GiB", CoreEnvironment.computeGoMemLimitMiB(8L * 1024L * 1024L * 1024L) == 256L);
        check("mem limit cap 12GiB", CoreEnvironment.computeGoMemLimitMiB(12L * 1024L * 1024L * 1024L) == 384L);
        check("mem limit cap 16GiB", CoreEnvironment.computeGoMemLimitMiB(16L * 1024L * 1024L * 1024L) == 384L);

        check("gogc 75 on >=11GiB", CoreEnvironment.computeGoGcPercent(12L * 1024L * 1024L * 1024L) == 75);
        check("gogc 45 on 8GiB", CoreEnvironment.computeGoGcPercent(8L * 1024L * 1024L * 1024L) == 45);
        check("gogc 35 on 4GiB", CoreEnvironment.computeGoGcPercent(4L * 1024L * 1024L * 1024L) == 35);

        check("gomaxprocs default 0", CoreEnvironment.computeGoMaxProcs(0) == 4);
        check("gomaxprocs floor 1", CoreEnvironment.computeGoMaxProcs(1) == 2);
        check("gomaxprocs mid 4", CoreEnvironment.computeGoMaxProcs(4) == 4);
        check("gomaxprocs Tensor G5 8 cores", CoreEnvironment.computeGoMaxProcs(8) == 5);
    }

    private static void testRuntimeManagerCpuFeatures() {
        check("cpuinfo null", !RuntimeManager.cpuSupportsAllEmulatedFeatures(null));
        check("cpuinfo empty", !RuntimeManager.cpuSupportsAllEmulatedFeatures(""));
        String fullCpuInfo = "processor\t: 0\nBogoMIPS\t: 38.40\n"
                + "Features\t: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp "
                + "cpuid asimdrdm jscvt fcma lrcpc dcpop sha3 sm3 sm4 asimddp sha512 sve "
                + "asimdfhm dit uscat ilrcpc flagm ssbs\n";
        check("cpuinfo all 6 emulated features supported",
                RuntimeManager.cpuSupportsAllEmulatedFeatures(fullCpuInfo));
        String missingIlrcpc = "Features\t: fp asimd atomics asimddp asimdrdm fcma lrcpc\n";
        check("cpuinfo missing ilrcpc rejected",
                !RuntimeManager.cpuSupportsAllEmulatedFeatures(missingIlrcpc));
        String wrongKey = "ProcessorFeatures\t: atomics asimddp asimdrdm fcma lrcpc ilrcpc\n";
        check("cpuinfo non-Features key ignored",
                !RuntimeManager.cpuSupportsAllEmulatedFeatures(wrongKey));
    }

    private static void testCoreEnvironmentCpuAndSidecars() {
        CoreEnvironment.CpuFeatures midRange = CoreEnvironment.parseCpuFeatures(
                "Features\t: fp asimd evtstrm aes pmull sha1 sha2 crc32\n", true, "qcom", "kona");
        check("midRange keeps aes/sha1/sha2", midRange.hasAes && midRange.hasSha1 && midRange.hasSha2 && !midRange.hasAtomics);
        checkEquals("midRange disables only atomics", "arm64.atomics=off", CoreEnvironment.buildArmGodebugFlags(midRange));

        CoreEnvironment.CpuFeatures mt676x = CoreEnvironment.parseCpuFeatures(
                "Features\t: fp asimd aes\n", true, "mt6765", "k65v1");
        check("mt676x detected", mt676x.isMt676x);
        check("mt676x disables cpu.all", CoreEnvironment.buildArmGodebugFlags(mt676x).contains("cpu.all=off"));
        check("mt676x disables sidecars", !CoreEnvironment.isSidecarsSupported(mt676x, false, 8L * 1024 * 1024 * 1024));

        CoreEnvironment.CpuFeatures flagship = new CoreEnvironment.CpuFeatures(true, true, true, true, true, false, true);
        check("flagship 6GB enables sidecars", CoreEnvironment.isSidecarsSupported(flagship, false, 5600L * 1024 * 1024));
        check("4GB device disables sidecars", !CoreEnvironment.isSidecarsSupported(flagship, false, 3800L * 1024 * 1024));
        check("isLowRamDevice disables sidecars", !CoreEnvironment.isSidecarsSupported(flagship, true, 8L * 1024 * 1024 * 1024));
    }

    private static void testCoreLogWriterRotation() throws Exception {
        File tmpDir = createTempTestDir("agy_log_rot_");
        try {
            CoreLogWriter.RotatingWriter writer = CoreLogWriter.open(tmpDir, "core.log", 1024L);
            String chunk = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
            for (int i = 0; i < 30; i++) {
                CoreLogWriter.writeRedactedLine(writer, i + ":" + chunk, false);
            }
            CoreLogWriter.closeQuietly(writer);

            File cur = new File(tmpDir, "logs/core.log");
            File prev = new File(tmpDir, "logs/core.prev.log");
            check("core.log exists after rotation", cur.isFile());
            check("core.prev.log created by in-session rotation", prev.isFile());
            check("current core.log bounded <= maxBytes", cur.length() <= 1024L);
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testCommandHistoryAndLogRingBuffer() {
        CommandHistory hist = new CommandHistory(10);
        for (int i = 0; i < 15; i++) {
            hist.record(new CommandRecord("id-" + i, 1000L + i, "echo " + i, 0, 1L, "", "", "SUCCESS", "test"));
        }
        List<CommandRecord> recentCmds = hist.getRecent(3);
        check("CommandHistory getRecent count == 3", recentCmds.size() == 3);
        checkEquals("CommandHistory oldest retained in window", "id-12", recentCmds.get(0).id);
        checkEquals("CommandHistory newest retained", "id-14", recentCmds.get(2).id);

        LogRingBuffer buf = new LogRingBuffer(50);
        for (int i = 0; i < 65; i++) {
            buf.append("core", "INFO", "line-" + i);
        }
        List<LogRingBuffer.LogEntry> recentLogs = buf.getRecent(4);
        check("LogRingBuffer getRecent count == 4", recentLogs.size() == 4);
        checkEquals("LogRingBuffer oldest retained in window", "line-61", recentLogs.get(0).text);
        checkEquals("LogRingBuffer newest retained", "line-64", recentLogs.get(3).text);
    }

    private static void testVpnSafeDnsAndNetworkWriter() {
        List<String> ordered = DnsCollector.filterAndOrderDns(
                Arrays.asList("0.0.0.0", "127.0.0.1", "fe80::1%wlan0", "2001:4860:4860::8888", "100.100.100.100", "100.100.100.100"));
        check("DnsCollector puts IPv4 before IPv6 and dedupes", ordered.size() == 2 && "100.100.100.100".equals(ordered.get(0)) && "2001:4860:4860::8888".equals(ordered.get(1)));
        List<String> fallback = DnsCollector.filterAndOrderDns(Arrays.asList("0.0.0.0", "::1"));
        check("DnsCollector fallback has 1.1.1.1", !fallback.isEmpty() && "1.1.1.1".equals(fallback.get(0)));

        String resolv = NetworkConfigWriter.formatResolvConf(ordered);
        check("resolv.conf omits rotate", !resolv.contains("rotate"));
        check("resolv.conf contains primary VPN DNS", resolv.contains("nameserver 100.100.100.100\n"));
    }

    private static void testManagedDocRefreshAndBootstrapCleanup() throws Exception {
        File tmpDir = createTempTestDir("agy_p2_test_");
        try {
            File doc = new File(tmpDir, "AGENTS.md");
            check("initial seed writes file", OnboardingSeeder.refreshManagedDocText("v1-doc", doc));
            checkEquals("initial doc content", "v1-doc", new String(Files.readAllBytes(doc.toPath()), StandardCharsets.UTF_8));

            check("same bundled doc is no-op", !OnboardingSeeder.refreshManagedDocText("v1-doc", doc));
            check("unmodified doc refreshes on upgrade", OnboardingSeeder.refreshManagedDocText("v2-doc", doc));
            checkEquals("upgraded doc content", "v2-doc", new String(Files.readAllBytes(doc.toPath()), StandardCharsets.UTF_8));

            Files.write(doc.toPath(), "user-custom-rules".getBytes(StandardCharsets.UTF_8));
            check("user-modified doc is preserved on upgrade", !OnboardingSeeder.refreshManagedDocText("v3-doc", doc));
            checkEquals("preserved custom doc", "user-custom-rules", new String(Files.readAllBytes(doc.toPath()), StandardCharsets.UTF_8));

            File prefix = new File(tmpDir, "prefix");
            File binDir = new File(prefix, "bin");
            check("mkdirs prefix/bin", binDir.mkdirs());
            File stale = new File(binDir, "stale");
            Files.write(stale.toPath(), "x".getBytes(StandardCharsets.UTF_8));
            File staged = new File(prefix, "bootstrap123.tar");
            Files.write(staged.toPath(), "tar".getBytes(StandardCharsets.UTF_8));
            BootstrapExtractor.cleanPrefixExcept(prefix, staged);
            check("partial bin dir cleaned before fallback", !binDir.exists());
            check("staged archive preserved", staged.isFile());

            File cacheDir = new File(tmpDir, "cache");
            File httpCache = new File(cacheDir, "WebView/Default/HTTP Cache/Code Cache/js");
            check("mkdirs httpCache", httpCache.mkdirs());
            Files.write(new File(httpCache, "stale_entry").toPath(), "v8".getBytes(StandardCharsets.UTF_8));
            check("pruneStaleWebViewHttpCache deletes cache",
                    com.agy.runtime.CoreInstaller.pruneStaleWebViewHttpCache(cacheDir));
            check("httpCache dir removed", !new File(cacheDir, "WebView/Default/HTTP Cache").exists());
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testCoreEnvironmentSigillFallback() {
        CoreEnvironment.CpuFeatures reliable =
                new CoreEnvironment.CpuFeatures(true, true, true, true, true, false, true);
        checkEquals("detected CPU keeps its flags", "", CoreEnvironment.buildArmGodebugFlags(reliable, false));
        check("forced safe flags disable every arm64 extension",
                CoreEnvironment.buildArmGodebugFlags(reliable, true).startsWith("cpu.all=off,"));

        try {
            check("safe fallback starts disabled", !CoreEnvironment.isSafeArmGodebugFallbackEnabled());
            CoreEnvironment.enableSafeArmGodebugFallback();
            check("safe fallback reports enabled", CoreEnvironment.isSafeArmGodebugFallbackEnabled());
            check("one-arg builder honours the fallback",
                    CoreEnvironment.buildArmGodebugFlags(reliable).startsWith("cpu.all=off,"));
        } finally {
            CoreEnvironment.resetSafeArmGodebugFallbackForTests();
        }
        check("reset restores detection-based flags", !CoreEnvironment.isSafeArmGodebugFallbackEnabled());
    }
}

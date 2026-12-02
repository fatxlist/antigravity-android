package com.agy.runtime;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;

import com.agy.install.EnvPaths;
import com.agy.util.AtomicFileWriter;
import com.agy.util.IoUtil;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Materializes a fully-onboarded state before the core starts, so the Welcome
 * wizard is skipped, and non-destructively seeds default Android MCP servers
 * ({@code android-device} and {@code chrome_devtools}) and bundled agent skills.
 * Idempotent and non-destructive: never overwrites user-defined MCP servers
 * or existing customized files.
 */
public final class OnboardingSeeder {

    private static final String TAG = "OnboardingSeeder";
    private static final String SEED_VERSION_MARKER = ".agy-seed-ver";
    private static final String ANDROID_MCP_SERVER_KEY = "android-device";
    private static final String CHROME_DEVTOOLS_MCP_SERVER_KEY = "chrome_devtools";
    private static final String GITHUB_MCP_SERVER_KEY = "github";
    public static final String TEMPLATE_INSTALL_UUID = "5b21c18a-32a1-46bf-95f3-19a809c25df0";
    private static final Pattern INSTALL_UUID_PATTERN =
            Pattern.compile("installation_uuid:\\s*\"([^\"]+)\"");

    private OnboardingSeeder() {
    }

    public static boolean isSeedUpToDate(File appData, File configDir, File projects, String expectedVersion) {
        if (appData == null || expectedVersion == null || expectedVersion.isEmpty()) {
            return false;
        }
        File marker = new File(appData, SEED_VERSION_MARKER);
        if (!marker.isFile()) {
            return false;
        }
        try (InputStream in = new FileInputStream(marker)) {
            if (!expectedVersion.equals(IoUtil.readAll(in, "UTF-8").trim())) {
                return false;
            }
        } catch (Exception e) {
            return false;
        }
        if (!isNonEmptyFile(new File(appData, "jetski_state.pbtxt"))
                || !isNonEmptyFile(new File(appData, "antigravity_state.pbtxt"))
                || !isNonEmptyFile(new File(appData, "mcp_config.json"))) {
            return false;
        }
        if (configDir != null) {
            if (!isNonEmptyFile(new File(configDir, "AGENTS.md"))
                    || !isNonEmptyFile(new File(configDir, "mcp_config.json"))
                    || !new File(configDir, "skills").isDirectory()
                    || !new File(configDir, "plugins/github").isDirectory()) {
                return false;
            }
        }
        if (projects != null && !isNonEmptyFile(new File(projects, "outside-of-project.json"))) {
            return false;
        }
        return true;
    }

    private static boolean isNonEmptyFile(File f) {
        return f != null && f.isFile() && f.length() > 0L;
    }

    public static void seed(Context appContext, File appData, File projects) {
        try {
            if (!appData.exists() && !appData.mkdirs()) {
                Log.w(TAG, "cannot create " + appData);
                return;
            }
            File configDir = projects != null ? projects.getParentFile() : null;
            String seedVersion = RuntimeConfig.APP_VERSION_CODE + ":" + RuntimeConfig.CORE_VERSION + ":"
                    + (com.agy.install.EnvInstaller.isInstalled(appContext) ? "env1" : "env0");
            if (isSeedUpToDate(appData, configDir, projects, seedVersion)) {
                Log.d(TAG, "onboarding seed up to date (" + seedVersion + ")");
                return;
            }

            File jetskiState = new File(appData, "jetski_state.pbtxt");
            File antigravityState = new File(appData, "antigravity_state.pbtxt");
            String installUuid = resolveInstallationUuid(jetskiState, antigravityState);
            seedStateFile(appContext, "jetski_state.pbtxt", jetskiState, installUuid);
            seedStateFile(appContext, "antigravity_state.pbtxt", antigravityState, installUuid);

            // Seed or refresh bundled AGENTS.md into ~/.gemini/config/AGENTS.md (only if unmodified by user)
            if (configDir != null && (configDir.isDirectory() || configDir.mkdirs())) {
                seedOrRefreshManagedDoc(appContext, "AGENTS.md", new File(configDir, "AGENTS.md"));
            }

            // Non-destructively register the bundled android-device and chrome_devtools stdio MCP servers
            seedMcpConfigs(appContext, appData, configDir);

            // Non-destructively copy bundled Antigravity skills
            seedSkills(appContext, appData, configDir);

            // Non-destructively seed bundled user plugins (e.g. GitHub Local)
            seedPlugins(appContext, configDir);

            // The project store resolves its projects here; without the
            // pseudo-project file it logs project_store_get_file_missing.
            if (projects != null) {
                if (!projects.exists() && !projects.mkdirs()) {
                    Log.w(TAG, "cannot create " + projects);
                    return;
                }
                File outside = new File(projects, "outside-of-project.json");
                if (!outside.isFile()) {
                    AtomicFileWriter.writeText(outside, "{}\n");
                }
            }
            AtomicFileWriter.writeText(new File(appData, SEED_VERSION_MARKER), seedVersion + "\n");
        } catch (Exception e) {
            Log.w(TAG, "onboarding seed failed (continuing): " + e.getMessage());
        }
    }

    private static void seedMcpConfigs(Context appContext, File appData, File configDir) {
        File filesDir = appContext.getFilesDir();
        File prefix = EnvPaths.prefix(appContext);
        File runtimeBin = new File(filesDir, RuntimePaths.BIN_DIR);
        File androidMcpBridge = new File(runtimeBin, "agy-mcp-android");
        File browserMcpBridge = new File(runtimeBin, "agy-mcp-browser");
        File githubMcpBridge = new File(runtimeBin, "agy-mcp-github");

        List<File> targets = new ArrayList<>();
        // v2.34.0 global MCP config path: ~/.gemini/config/mcp_config.json
        if (configDir != null) {
            targets.add(new File(configDir, "mcp_config.json"));
        }
        // Keep appData and legacy antigravity paths in sync as well
        addUniqueFile(targets, new File(appData, "mcp_config.json"));
        File geminiDir = appData.getParentFile();
        if (geminiDir != null) {
            addUniqueFile(targets, new File(new File(geminiDir, "antigravity"), "mcp_config.json"));
        }

        String homePath = filesDir.getAbsolutePath();
        String prefixPath = prefix.getAbsolutePath();
        String runtimeBinPath = runtimeBin.getAbsolutePath();

        for (File target : targets) {
            try {
                mergeBundledMcpServers(
                        target,
                        androidMcpBridge.getAbsolutePath(),
                        browserMcpBridge.getAbsolutePath(),
                        githubMcpBridge.getAbsolutePath(),
                        homePath,
                        prefixPath,
                        runtimeBinPath);
            } catch (Exception e) {
                Log.w(TAG, "failed seeding mcp_config at " + target + ": " + e.getMessage());
            }
        }
    }

    public static void mergeBundledMcpServers(File target,
                                              String androidMcpCmd,
                                              String browserMcpCmd,
                                              String githubMcpCmd,
                                              String homePath,
                                              String prefixPath,
                                              String runtimeBinPath) throws Exception {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            Log.w(TAG, "cannot create mcp_config parent dir: " + parent);
            return;
        }

        JSONObject root;
        if (target.isFile() && target.length() > 0L) {
            String existingText;
            try (FileInputStream in = new FileInputStream(target)) {
                existingText = IoUtil.readAll(in, "UTF-8").trim();
            }
            if (existingText.isEmpty()) {
                root = new JSONObject();
            } else {
                try {
                    root = new JSONObject(existingText);
                } catch (Exception parseErr) {
                    Log.w(TAG, "leaving invalid user mcp_config.json untouched: " + target);
                    return;
                }
            }
        } else {
            root = new JSONObject();
        }

        JSONObject mcpServers = root.optJSONObject("mcpServers");
        if (mcpServers == null) {
            mcpServers = new JSONObject();
            root.put("mcpServers", mcpServers);
        }

        boolean changed = false;
        changed |= ensureMcpServerEntry(
                mcpServers,
                ANDROID_MCP_SERVER_KEY,
                androidMcpCmd,
                "/usr/bin/agy-mcp-android",
                homePath,
                prefixPath,
                runtimeBinPath);
        changed |= ensureMcpServerEntry(
                mcpServers,
                CHROME_DEVTOOLS_MCP_SERVER_KEY,
                browserMcpCmd,
                "/usr/bin/agy-mcp-browser",
                homePath,
                prefixPath,
                runtimeBinPath);
        changed |= ensureMcpServerEntry(
                mcpServers,
                GITHUB_MCP_SERVER_KEY,
                githubMcpCmd,
                "/usr/bin/agy-mcp-github",
                homePath,
                prefixPath,
                runtimeBinPath);

        if (!changed) {
            Log.d(TAG, "bundled MCP servers already current in " + target);
            return;
        }

        AtomicFileWriter.writeText(target, root.toString(2) + "\n");
        Log.i(TAG, "seeded/updated bundled MCP servers in " + target);
    }

    private static boolean ensureMcpServerEntry(JSONObject mcpServers,
                                                String serverKey,
                                                String bridgeCommand,
                                                String legacyPrefixSuffix,
                                                String homePath,
                                                String prefixPath,
                                                String runtimeBinPath) throws Exception {
        String ldLibraryPath = prefixPath + "/lib";
        String pathEnv = runtimeBinPath + ":" + prefixPath + "/bin:/system/bin";

        if (mcpServers.has(serverKey)) {
            JSONObject existing = mcpServers.optJSONObject(serverKey);
            if (existing == null) {
                return false;
            }
            String existingCmd = existing.optString("command", "").trim();
            boolean isDockerGithub = GITHUB_MCP_SERVER_KEY.equals(serverKey)
                    && ("docker".equals(existingCmd) || existingCmd.endsWith("/docker"));
            boolean isStaleLegacy = existingCmd.endsWith(legacyPrefixSuffix) || isDockerGithub;
            boolean isOurBridge = bridgeCommand.equals(existingCmd);
            if (!isStaleLegacy && !isOurBridge) {
                // User customized this server entry; leave untouched.
                return false;
            }
            boolean updated = false;
            if (isStaleLegacy) {
                existing.put("command", bridgeCommand);
                if (isDockerGithub) {
                    existing.put("args", new JSONArray());
                }
                updated = true;
            }
            JSONObject envObj = existing.optJSONObject("env");
            if (envObj == null) {
                envObj = new JSONObject();
                existing.put("env", envObj);
                updated = true;
            }
            if (!homePath.equals(envObj.optString("HOME", ""))) {
                envObj.put("HOME", homePath);
                updated = true;
            }
            if (!prefixPath.equals(envObj.optString("PREFIX", ""))) {
                envObj.put("PREFIX", prefixPath);
                updated = true;
            }
            if (!ldLibraryPath.equals(envObj.optString("LD_LIBRARY_PATH", ""))) {
                envObj.put("LD_LIBRARY_PATH", ldLibraryPath);
                updated = true;
            }
            if (!pathEnv.equals(envObj.optString("PATH", ""))) {
                envObj.put("PATH", pathEnv);
                updated = true;
            }
            return updated;
        }

        JSONObject serverSpec = new JSONObject();
        serverSpec.put("command", bridgeCommand);
        serverSpec.put("args", new JSONArray());
        JSONObject envObj = new JSONObject();
        envObj.put("HOME", homePath);
        envObj.put("PREFIX", prefixPath);
        envObj.put("LD_LIBRARY_PATH", ldLibraryPath);
        envObj.put("PATH", pathEnv);
        serverSpec.put("env", envObj);

        mcpServers.put(serverKey, serverSpec);
        return true;
    }

    private static void seedSkills(Context appContext, File appData, File configDir) {
        List<File> targetSkillRoots = new ArrayList<>();
        // v2.34.0 global skills path: ~/.gemini/config/skills
        if (configDir != null) {
            targetSkillRoots.add(new File(configDir, "skills"));
        }
        addUniqueFile(targetSkillRoots, new File(appData, "skills"));
        File geminiDir = appData.getParentFile();
        if (geminiDir != null) {
            addUniqueFile(targetSkillRoots, new File(new File(geminiDir, "antigravity"), "skills"));
        }

        // Primary source: APK assets/runtime/seed/skills/**
        int seededFromAssets = 0;
        try {
            seededFromAssets = copySkillAssetsRecursive(
                    appContext.getAssets(),
                    RuntimePaths.SEED_ASSET + "/skills",
                    "",
                    targetSkillRoots);
        } catch (Exception e) {
            Log.w(TAG, "failed seeding skills from assets: " + e.getMessage());
        }

        // Secondary fallback: overlay skills in <PREFIX>/etc/antigravity/skills/**
        int seededFromOverlay = 0;
        try {
            File overlaySkills = new File(EnvPaths.prefix(appContext), "etc/antigravity/skills");
            if (overlaySkills.isDirectory()) {
                seededFromOverlay = copySkillFilesRecursive(overlaySkills, "", targetSkillRoots);
            }
        } catch (Exception e) {
            Log.w(TAG, "failed seeding skills from env overlay: " + e.getMessage());
        }

        if (seededFromAssets > 0 || seededFromOverlay > 0) {
            Log.i(TAG, "seeded bundled skills (assets=" + seededFromAssets
                    + ", overlay=" + seededFromOverlay + ")");
        }
    }

    private static void seedPlugins(Context appContext, File configDir) {
        if (configDir == null) {
            return;
        }
        File githubRoot = new File(configDir, "plugins/github");
        List<File> targets = new ArrayList<>();
        targets.add(githubRoot);
        int written = 0;
        try {
            written = copySkillAssetsRecursive(
                    appContext.getAssets(),
                    RuntimePaths.PLUGINS_ASSET + "/github",
                    "",
                    targets);
        } catch (Exception e) {
            Log.w(TAG, "failed seeding github plugin: " + e.getMessage());
        }
        if (written > 0) {
            Log.i(TAG, "seeded bundled github plugin files=" + written);
        }
    }

    private static void addUniqueFile(List<File> list, File candidate) {
        if (candidate == null) {
            return;
        }
        for (File existing : list) {
            if (existing.equals(candidate)) {
                return;
            }
        }
        list.add(candidate);
    }

    private static int copySkillAssetsRecursive(AssetManager assets, String assetPath,
                                                String relPath, List<File> targetRoots) {
        String[] children;
        try {
            children = assets.list(assetPath);
        } catch (Exception e) {
            return 0;
        }
        if (children != null && children.length > 0) {
            int count = 0;
            for (String child : children) {
                String nextAsset = assetPath + "/" + child;
                String nextRel = relPath.isEmpty() ? child : relPath + "/" + child;
                count += copySkillAssetsRecursive(assets, nextAsset, nextRel, targetRoots);
            }
            return count;
        }
        if (relPath.isEmpty()) {
            return 0;
        }

        byte[] content = null;
        int written = 0;
        for (File root : targetRoots) {
            File target = new File(root, relPath);
            if (target.isFile() && target.length() > 0L) {
                continue;
            }
            try {
                if (content == null) {
                    try (InputStream in = assets.open(assetPath)) {
                        content = IoUtil.readAllBytes(in);
                    }
                }
                if (writeIfParentReady(target, content)) {
                    written++;
                }
            } catch (Exception e) {
                Log.d(TAG, "skipping asset skill entry " + assetPath + ": " + e.getMessage());
            }
        }
        return written;
    }

    private static int copySkillFilesRecursive(File srcDir, String relPath, List<File> targetRoots) {
        File[] children = srcDir.listFiles();
        if (children == null || children.length == 0) {
            return 0;
        }
        int written = 0;
        for (File child : children) {
            String nextRel = relPath.isEmpty() ? child.getName() : relPath + "/" + child.getName();
            if (child.isDirectory()) {
                written += copySkillFilesRecursive(child, nextRel, targetRoots);
            } else if (child.isFile()) {
                byte[] content = null;
                for (File root : targetRoots) {
                    File target = new File(root, nextRel);
                    if (target.isFile() && target.length() > 0L) {
                        continue;
                    }
                    try {
                        if (content == null) {
                            try (FileInputStream in = new FileInputStream(child)) {
                                content = IoUtil.readAllBytes(in);
                            }
                        }
                        if (writeIfParentReady(target, content)) {
                            written++;
                        }
                    } catch (Exception e) {
                        Log.d(TAG, "failed copying overlay skill " + child + ": " + e.getMessage());
                    }
                }
            }
        }
        return written;
    }

    private static boolean writeIfParentReady(File target, byte[] bytes) {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return false;
        }
        File tmp;
        try {
            tmp = File.createTempFile(target.getName() + ".", ".tmp", parent);
        } catch (Exception e) {
            return false;
        }
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
            out.write(bytes);
            out.flush();
        } catch (Exception e) {
            IoUtil.deleteQuietly(tmp);
            return false;
        }
        if (tmp.renameTo(target)) {
            return true;
        }
        if (target.delete() && tmp.renameTo(target)) {
            return true;
        }
        IoUtil.deleteQuietly(tmp);
        return false;
    }

    public static String replaceTemplateUuid(String content, String installationUuid) {
        if (content == null || installationUuid == null || installationUuid.trim().isEmpty()) {
            return content;
        }
        return content.replace(TEMPLATE_INSTALL_UUID, installationUuid.trim());
    }

    private static String resolveInstallationUuid(File primary, File secondary) {
        String existing = extractInstallationUuid(primary);
        if (existing != null) {
            return existing;
        }
        existing = extractInstallationUuid(secondary);
        if (existing != null) {
            return existing;
        }
        return UUID.randomUUID().toString();
    }

    private static String extractInstallationUuid(File stateFile) {
        if (stateFile == null || !stateFile.isFile() || stateFile.length() == 0) {
            return null;
        }
        try (InputStream in = new FileInputStream(stateFile)) {
            String content = IoUtil.readAll(in, "UTF-8");
            Matcher m = INSTALL_UUID_PATTERN.matcher(content);
            if (m.find()) {
                String uuid = m.group(1) != null ? m.group(1).trim() : "";
                if (!uuid.isEmpty() && !TEMPLATE_INSTALL_UUID.equals(uuid)) {
                    return uuid;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static void seedStateFile(Context appContext, String assetName, File target,
                                      String installationUuid)
            throws Exception {
        if (target.isFile() && target.length() > 0) {
            Log.i(TAG, "state present; left untouched: " + target);
            return;
        }
        try (InputStream in = appContext.getAssets().open(
                RuntimePaths.SEED_ASSET + "/" + assetName)) {
            String content = IoUtil.readAll(in, "UTF-8");
            if (installationUuid != null) {
                content = replaceTemplateUuid(content, installationUuid);
            }
            AtomicFileWriter.writeText(target, content);
        }
        Log.i(TAG, "seeded onboarding state (was missing): " + target);
    }

    /**
     * Seeds or refreshes a bundled doc (like AGENTS.md) across APK upgrades,
     * preserving user customizations if the on-disk hash differs from the last
     * seeded bundled hash.
     */
    public static void seedOrRefreshManagedDoc(Context appContext, String assetName, File target) {
        try (InputStream in = appContext.getAssets().open(RuntimePaths.SEED_ASSET + "/" + assetName)) {
            String bundled = IoUtil.readAll(in, "UTF-8");
            refreshManagedDocText(bundled, target);
        } catch (Exception e) {
            Log.w(TAG, "managed doc refresh skipped for " + assetName + ": " + e.getMessage());
        }
    }

    /** Pure-JVM testable helper for refreshing unmodified managed docs. */
    public static boolean refreshManagedDocText(String bundledContent, File target) throws Exception {
        if (bundledContent == null || target == null) {
            return false;
        }
        String bundledHash = com.agy.util.Sha256.of(new java.io.ByteArrayInputStream(
                bundledContent.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        File marker = new File(target.getParentFile(), target.getName() + ".seeded.sha256");

        if (!target.isFile() || target.length() == 0) {
            AtomicFileWriter.writeText(target, bundledContent);
            AtomicFileWriter.writeText(marker, bundledHash + "\n");
            Log.i(TAG, "seeded managed doc: " + target);
            return true;
        }

        String currentHash = com.agy.util.Sha256.of(target);
        if (bundledHash.equalsIgnoreCase(currentHash)) {
            if (!marker.isFile()) {
                AtomicFileWriter.writeText(marker, bundledHash + "\n");
            }
            return false;
        }

        String lastSeededHash = "";
        if (marker.isFile()) {
            try (InputStream min = new FileInputStream(marker)) {
                lastSeededHash = IoUtil.readAll(min, "UTF-8").trim();
            }
        }
        if (lastSeededHash.equalsIgnoreCase(currentHash)) {
            AtomicFileWriter.writeText(target, bundledContent);
            AtomicFileWriter.writeText(marker, bundledHash + "\n");
            Log.i(TAG, "refreshed unmodified managed doc on upgrade: " + target);
            return true;
        }
        Log.i(TAG, "managed doc customized by user; preserved: " + target);
        return false;
    }
}

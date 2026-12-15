package com.agy.oauth;

import android.content.Context;
import android.system.Os;
import android.util.Log;

import com.agy.util.IoUtil;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Persistent, owner-only (0600) vault of every Antigravity account the user has
 * signed into. Snapshots the standalone OAuth token payload together with
 * display metadata so switching accounts is fast and never exposes raw tokens
 * to WebView JavaScript.
 */
public final class AccountVaultStore {

    private static final String TAG = "AccountVaultStore";
    private static final String VAULT_FILE = "agy-account-vault.json";
    private static final int VAULT_VERSION = 1;
    private static final int MAX_FILE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_SNAPSHOT_JSON_BYTES = 64 * 1024;
    private static final int MAX_QUOTA_BUCKETS = 8;
    public static final long MAX_COOLDOWN_MS = 7L * 24L * 60L * 60L * 1000L;
    private static final long SUMMARY_FRESH_MS = 10L * 60L * 1000L;
    private static final long DEFAULT_SHORT_COOLDOWN_MS = 16L * 60L * 1000L;
    private static final Object LOCK = new Object();

    public static final class ResetDue {
        public final String accountId;
        public final String email;
        public final String name;
        public final String label;
        public final long resetAtMs;

        public ResetDue(String accountId, String email, String name, String label, long resetAtMs) {
            this.accountId = accountId;
            this.email = email;
            this.name = name;
            this.label = label;
            this.resetAtMs = resetAtMs;
        }
    }

    private AccountVaultStore() {
    }

    private static final class VaultFileLock implements AutoCloseable {
        private final RandomAccessFile raf;
        private final FileChannel channel;
        private final FileLock lock;

        VaultFileLock(RandomAccessFile raf, FileChannel channel, FileLock lock) {
            this.raf = raf;
            this.channel = channel;
            this.lock = lock;
        }

        @Override
        public void close() {
            try { if (lock != null) lock.release(); } catch (Throwable ignored) {}
            try { if (channel != null) channel.close(); } catch (Throwable ignored) {}
            try { if (raf != null) raf.close(); } catch (Throwable ignored) {}
        }
    }

    private static VaultFileLock acquireVaultFileLock(File vaultFile) {
        if (vaultFile == null) {
            return null;
        }
        try {
            File dir = vaultFile.getParentFile();
            if (dir != null && !dir.exists()) {
                dir.mkdirs();
            }
            RandomAccessFile raf = new RandomAccessFile(vaultFile.getAbsolutePath() + ".lock", "rw");
            FileChannel ch = raf.getChannel();
            FileLock fl = ch.lock();
            return new VaultFileLock(raf, ch, fl);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static File vaultFile(Context context) {
        if (context == null) {
            return null;
        }
        return new File(new File(context.getFilesDir(), OAuthConstants.TOKEN_DIR), VAULT_FILE);
    }

    private static final java.util.concurrent.ExecutorService QUOTA_SCHED_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "AgyQuotaSched");
                t.setDaemon(true);
                return t;
            });

    private static void scheduleNextAsync(final Context context) {
        if (context == null) {
            return;
        }
        final Context appCtx = context.getApplicationContext();
        QUOTA_SCHED_EXECUTOR.execute(() -> QuotaResetNotifier.scheduleNext(appCtx));
    }

    /** Captures the active token (if valid) + profile metadata and returns public account list JSON. */
    public static String syncCurrentAccount(Context context, String profileJson) {
        String res = syncCurrentAccount(OAuthTokenStore.tokenFile(context), vaultFile(context), profileJson);
        scheduleNextAsync(context);
        return res;
    }

    /** File-based overload for pure JVM testing and isolated token storage. */
    public static String syncCurrentAccount(File tokenFile, File vaultFile, String profileJson) {
        synchronized (LOCK) {
            try (VaultFileLock vaultLock = acquireVaultFileLock(vaultFile)) {
                if (vaultLock == null) {
                    // no-op: satisfies -Xlint:try
                }
                SyncOutcome outcome = syncCurrentAccountLocked(tokenFile, vaultFile, profileJson);
                if (outcome != null && outcome.vault != null) {
                    return listAccountsFromVault(tokenFile, outcome.vault, outcome.activeId).toString();
                }
                return listAccountsLocked(tokenFile, vaultFile).toString();
            }
        }
    }

    /** Returns sanitized public account descriptors sorted active-first, then most recently used. */
    public static String listAccountsJson(Context context) {
        return listAccountsJson(OAuthTokenStore.tokenFile(context), vaultFile(context));
    }

    public static String listAccountsJson(File tokenFile, File vaultFile) {
        synchronized (LOCK) {
            try (VaultFileLock vaultLock = acquireVaultFileLock(vaultFile)) {
                if (vaultLock == null) {
                    // no-op: satisfies -Xlint:try
                }
                return listAccountsLocked(tokenFile, vaultFile).toString();
            }
        }
    }

    /** Switches the active standalone OAuth token file to {@code accountId}, preserving outgoing token. */
    public static String activateAccount(Context context, String accountId, String outgoingProfileJson) {
        return activateAccount(OAuthTokenStore.tokenFile(context), vaultFile(context), accountId, outgoingProfileJson);
    }

    public static String activateAccount(File tokenFile, File vaultFile,
                                         String accountId, String outgoingProfileJson) {
        synchronized (LOCK) {
            try (VaultFileLock vaultLock = acquireVaultFileLock(vaultFile)) {
                if (vaultLock == null) {
                    // no-op: satisfies -Xlint:try
                }
                JSONObject result = new JSONObject();
            try {
                if (tokenFile == null || vaultFile == null) {
                    result.put("ok", false);
                    result.put("error", "missing_storage_path");
                    return result.toString();
                }
                String targetId = accountId != null ? accountId.trim() : "";
                if (targetId.isEmpty()) {
                    result.put("ok", false);
                    result.put("error", "missing_account_id");
                    return result.toString();
                }
                syncCurrentAccountLocked(tokenFile, vaultFile, outgoingProfileJson);
                JSONObject vault = readVaultLocked(vaultFile);
                JSONArray accounts = vault.optJSONArray("accounts");
                JSONObject target = null;
                if (accounts != null) {
                    for (int i = 0; i < accounts.length(); i++) {
                        JSONObject item = accounts.optJSONObject(i);
                        if (item != null && targetId.equals(item.optString("id", ""))) {
                            target = item;
                            break;
                        }
                    }
                }
                if (target == null) {
                    result.put("ok", false);
                    result.put("error", "account_not_found");
                    return result.toString();
                }
                String tokenPayload = target.optString("token_json", "");
                if (!isValidTokenJson(tokenPayload)) {
                    result.put("ok", false);
                    result.put("error", "missing_saved_token");
                    return result.toString();
                }
                String targetEmail = firstNonEmpty(target.optString("email", ""));
                String tokenEmail = extractTokenEmail(parseJsonObjectSafe(tokenPayload));
                if (!targetEmail.isEmpty() && !tokenEmail.isEmpty()
                        && !targetEmail.equalsIgnoreCase(tokenEmail)) {
                    result.put("ok", false);
                    result.put("error", "token_email_mismatch");
                    return result.toString();
                }
                if (!writeActiveTokenAtomic(tokenFile, tokenPayload)) {
                    result.put("ok", false);
                    result.put("error", "cannot_write_token");
                    return result.toString();
                }
                target.put("last_used_at_ms", System.currentTimeMillis());
                vault.put("active_account_id", targetId);
                writePrivateAtomic(vaultFile, vault.toString(2));
                result.put("ok", true);
                result.put("accountId", targetId);
                result.put("email", target.optString("email", ""));
                result.put("accounts", listAccountsLocked(tokenFile, vaultFile));
            } catch (Exception e) {
                Log.w(TAG, "activateAccount failed: " + e.getMessage());
                try {
                    result.put("ok", false);
                    result.put("error", "activate_failed");
                } catch (Exception ignored) {
                }
            }
            return result.toString();
            }
        }
    }

    /** Deletes a saved account from the vault and returns the updated public account list JSON. */
    public static String removeAccount(Context context, String accountId) {
        String res = removeAccount(OAuthTokenStore.tokenFile(context), vaultFile(context), accountId);
        QuotaResetNotifier.scheduleNext(context);
        return res;
    }

    /** Marks the active or given account as temporarily quota-limited until {@code limitedUntilMs}. */
    public static String markAccountQuotaStatus(Context context, String accountId,
                                                long limitedUntilMs, String errorCode) {
        return markAccountQuotaStatus(context, accountId, limitedUntilMs, errorCode, "");
    }

    /** Marks the active or given account as temporarily quota-limited with an optional model/bucket label. */
    public static String markAccountQuotaStatus(Context context, String accountId,
                                                long limitedUntilMs, String errorCode, String modelLabel) {
        String res = markAccountQuotaStatus(
                OAuthTokenStore.tokenFile(context), vaultFile(context),
                accountId, limitedUntilMs, errorCode, modelLabel);
        scheduleNextAsync(context);
        return res;
    }

    public static String markAccountQuotaStatus(File tokenFile, File vaultFile, String accountId,
                                                long limitedUntilMs, String errorCode) {
        return markAccountQuotaStatus(tokenFile, vaultFile, accountId, limitedUntilMs, errorCode, "");
    }

    public static String markAccountQuotaStatus(File tokenFile, File vaultFile, String accountId,
                                                long limitedUntilMs, String errorCode, String modelLabel) {
        synchronized (LOCK) {
            try (VaultFileLock vaultLock = acquireVaultFileLock(vaultFile)) {
                if (vaultLock == null) {
                    // no-op: satisfies -Xlint:try
                }
                JSONObject vault = null;
                String resolvedActiveId = null;
                try {
                    if (vaultFile == null) {
                        return "[]";
                    }
                vault = readVaultLocked(vaultFile);
                resolvedActiveId = resolveActiveAccountId(tokenFile, vault);
                String targetId = accountId != null ? accountId.trim() : "";
                if (targetId.isEmpty()) {
                    targetId = resolvedActiveId;
                }
                JSONArray accounts = vault.optJSONArray("accounts");
                if (accounts != null && !targetId.isEmpty()) {
                    long nowMs = System.currentTimeMillis();
                    String cleanLabel = truncateText(modelLabel != null ? modelLabel : "", 64);
                    for (int i = 0; i < accounts.length(); i++) {
                        JSONObject item = accounts.optJSONObject(i);
                        if (item != null && targetId.equals(item.optString("id", ""))) {
                            long effectiveUntil = Math.max(0L, limitedUntilMs);
                            if (effectiveUntil > nowMs && (effectiveUntil - nowMs) <= DEFAULT_SHORT_COOLDOWN_MS) {
                                long snapReset = findExhaustedResetAtMs(item.optJSONObject("quota_snapshot"), nowMs);
                                if (snapReset > effectiveUntil && snapReset <= nowMs + MAX_COOLDOWN_MS) {
                                    effectiveUntil = snapReset;
                                }
                            }
                            item.put("quota_limited_until_ms", effectiveUntil);
                            item.put("last_error_code", errorCode != null ? errorCode.trim() : "");
                            item.put("last_error_at_ms", nowMs);
                            if (effectiveUntil > nowMs) {
                                item.put("quota_reset_watch_ms", effectiveUntil);
                                if (!cleanLabel.isEmpty()) {
                                    item.put("quota_reset_label", cleanLabel);
                                } else if (item.optString("quota_reset_label", "").isEmpty()) {
                                    item.put("quota_reset_label", "Quota");
                                }
                            }
                            writePrivateAtomic(vaultFile, vault.toString(2));
                            break;
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "markAccountQuotaStatus failed: " + e.getMessage());
            }
            if (vault != null) {
                return listAccountsFromVault(tokenFile, vault, resolvedActiveId).toString();
            }
            return listAccountsLocked(tokenFile, vaultFile).toString();
            }
        }
    }

    /** Persists a normalized quota snapshot JSON payload onto the active or specified account. */
    public static boolean updateQuotaSnapshot(Context context, String accountIdOrEmpty, String snapshotJson) {
        boolean saved = updateQuotaSnapshot(
                OAuthTokenStore.tokenFile(context), vaultFile(context), accountIdOrEmpty, snapshotJson);
        if (saved) {
            scheduleNextAsync(context);
        }
        return saved;
    }

    /** Pure-JVM testable overload persisting normalized quota buckets atomically ({@code 0600}). */
    public static boolean updateQuotaSnapshot(File tokenFile, File vaultFile,
                                              String accountIdOrEmpty, String snapshotJson) {
        if (vaultFile == null || snapshotJson == null || snapshotJson.trim().isEmpty()
                || snapshotJson.length() > MAX_SNAPSHOT_JSON_BYTES) {
            return false;
        }
        synchronized (LOCK) {
            try (VaultFileLock vaultLock = acquireVaultFileLock(vaultFile)) {
                if (vaultLock == null) {
                    // no-op: satisfies -Xlint:try
                }
                try {
                    JSONObject raw = new JSONObject(snapshotJson);
                long nowMs = System.currentTimeMillis();
                JSONObject sanitized = sanitizeQuotaSnapshot(raw, nowMs);
                if (sanitized == null) {
                    return false;
                }
                JSONObject vault = readVaultLocked(vaultFile);
                String targetId = accountIdOrEmpty != null ? accountIdOrEmpty.trim() : "";
                if (targetId.isEmpty()) {
                    targetId = resolveActiveAccountId(tokenFile, vault);
                }
                if (targetId.isEmpty()) {
                    return false;
                }
                JSONArray accounts = vault.optJSONArray("accounts");
                if (accounts == null) {
                    return false;
                }
                String newSource = sanitized.optString("source", "");
                double resolvedMin = optDoubleOr(sanitized, "minRemainingFraction", 1.0d);
                for (int i = 0; i < accounts.length(); i++) {
                    JSONObject item = accounts.optJSONObject(i);
                    if (item != null && targetId.equals(item.optString("id", ""))) {
                        JSONObject prevSnap = item.optJSONObject("quota_snapshot");
                        if (prevSnap != null
                                && "summary".equals(prevSnap.optString("source", ""))
                                && "models".equals(newSource)) {
                            long prevUpdated = prevSnap.optLong("updatedAtMs", 0L);
                            if (prevUpdated > 0L && (nowMs - prevUpdated) < SUMMARY_FRESH_MS && resolvedMin > 0.001d) {
                                return false;
                            }
                        }
                        item.put("quota_snapshot", sanitized);
                        applySnapshotQuotaWatchLocked(item, sanitized, nowMs);
                        return writePrivateAtomic(vaultFile, vault.toString(2));
                    }
                }
                return false;
            } catch (Exception e) {
                Log.w(TAG, "updateQuotaSnapshot failed: " + e.getMessage());
                return false;
            }
            }
        }
    }

    /**
     * Computes effective minimum remaining quota fraction {@code [0.0, 1.0]} for an account
     * at {@code nowMs}, accounting for active cooldowns and reset-time recovery, or
     * {@code -1.0} if no quota telemetry has been recorded.
     */
    public static double computeEffectiveRemaining(JSONObject item, long nowMs) {
        if (item == null) {
            return -1.0d;
        }
        if (item.optLong("quota_limited_until_ms", 0L) > nowMs) {
            return 0.0d;
        }
        JSONObject snap = item.optJSONObject("quota_snapshot");
        if (snap == null) {
            return -1.0d;
        }
        JSONArray buckets = snap.optJSONArray("buckets");
        if (buckets != null && buckets.length() > 0) {
            double minFrac = 2.0d;
            boolean saw = false;
            for (int i = 0; i < buckets.length(); i++) {
                JSONObject b = buckets.optJSONObject(i);
                if (b == null) {
                    continue;
                }
                double rem = optDoubleOr(b, "remainingFraction", -1.0d);
                if (Double.isNaN(rem) || Double.isInfinite(rem) || rem < 0.0d) {
                    continue;
                }
                long resetAt = b.optLong("resetAtMs", 0L);
                double eff = (resetAt > 0L && resetAt <= nowMs) ? 1.0d : clampUnit(rem);
                if (eff < minFrac) {
                    minFrac = eff;
                }
                saw = true;
            }
            if (saw) {
                return minFrac;
            }
        }
        double direct = optDoubleOr(snap, "minRemainingFraction", -1.0d);
        if (!Double.isNaN(direct) && !Double.isInfinite(direct) && direct >= 0.0d) {
            long earliestReset = snap.optLong("earliestResetAtMs", 0L);
            if (earliestReset > 0L && earliestReset <= nowMs) {
                return 1.0d;
            }
            return clampUnit(direct);
        }
        return -1.0d;
    }

    /** Returns JSON for the next non-active healthy account, or "{}" if none is available. */
    public static String findNextHealthyAccount(Context context) {
        return findNextHealthyAccount(OAuthTokenStore.tokenFile(context), vaultFile(context), System.currentTimeMillis());
    }

    public static String findNextHealthyAccount(File tokenFile, File vaultFile, long nowMs) {
        synchronized (LOCK) {
            try (VaultFileLock vaultLock = acquireVaultFileLock(vaultFile)) {
                if (vaultLock == null) {
                    // no-op: satisfies -Xlint:try
                }
                try {
                    if (vaultFile == null) {
                        return "{}";
                    }
                JSONObject vault = readVaultLocked(vaultFile);
                String activeId = resolveActiveAccountId(tokenFile, vault);
                JSONArray accounts = vault.optJSONArray("accounts");
                if (accounts == null) {
                    return "{}";
                }
                List<JSONObject> items = new ArrayList<>();
                for (int i = 0; i < accounts.length(); i++) {
                    JSONObject item = accounts.optJSONObject(i);
                    if (item != null && !item.optString("id", "").isEmpty()) {
                        items.add(item);
                    }
                }
                JSONObject best = pickBestHealthyAlternative(items, activeId, nowMs);
                if (best == null) {
                    return "{}";
                }
                String bestId = best.optString("id", "");
                return toPublicAccount(best, activeId, nowMs, bestId).toString();
            } catch (Exception e) {
                Log.w(TAG, "findNextHealthyAccount failed: " + e.getMessage());
                return "{}";
            }
            }
        }
    }

    public static String removeAccount(File tokenFile, File vaultFile, String accountId) {
        synchronized (LOCK) {
            try (VaultFileLock vaultLock = acquireVaultFileLock(vaultFile)) {
                if (vaultLock == null) {
                    // no-op: satisfies -Xlint:try
                }
                try {
                    if (vaultFile == null) {
                        return "[]";
                    }
                String targetId = accountId != null ? accountId.trim() : "";
                if (!targetId.isEmpty()) {
                    JSONObject vault = readVaultLocked(vaultFile);
                    JSONArray accounts = vault.optJSONArray("accounts");
                    JSONArray next = new JSONArray();
                    if (accounts != null) {
                        for (int i = 0; i < accounts.length(); i++) {
                            JSONObject item = accounts.optJSONObject(i);
                            if (item != null && !targetId.equals(item.optString("id", ""))) {
                                next.put(item);
                            }
                        }
                    }
                    vault.put("accounts", next);
                    if (targetId.equals(vault.optString("active_account_id", ""))) {
                        vault.put("active_account_id", "");
                    }
                    writePrivateAtomic(vaultFile, vault.toString(2));
                }
            } catch (Exception e) {
                Log.w(TAG, "removeAccount failed: " + e.getMessage());
            }
            return listAccountsLocked(tokenFile, vaultFile).toString();
            }
        }
    }

    private static SyncOutcome syncCurrentAccountLocked(File tokenFile, File vaultFile, String profileJson) {
        if (tokenFile == null || vaultFile == null) {
            return null;
        }
        String rawToken = readActiveTokenText(tokenFile);
        if (!isValidTokenJson(rawToken)) {
            return null;
        }
        try {
            JSONObject profile = parseJsonObjectSafe(profileJson);
            JSONObject tokenObj = parseJsonObjectSafe(rawToken);
            String tokenEmail = extractTokenEmail(tokenObj);
            String profileEmail = firstNonEmpty(profile.optString("email", ""));
            boolean profileMismatch = !tokenEmail.isEmpty() && !profileEmail.isEmpty()
                    && !tokenEmail.equalsIgnoreCase(profileEmail);
            String email = !tokenEmail.isEmpty() ? tokenEmail : profileEmail;
            String name = profileMismatch ? "" : firstNonEmpty(profile.optString("name", ""));
            String avatarUrl = profileMismatch ? "" : firstNonEmpty(profile.optString("avatarUrl", ""), profile.optString("avatar_url", ""));
            String tier = profileMismatch ? "" : firstNonEmpty(profile.optString("tier", ""));
            String projectId = profileMismatch ? "" : firstNonEmpty(profile.optString("projectId", ""), profile.optString("project_id", ""));
            String location = profileMismatch ? "" : firstNonEmpty(profile.optString("location", ""));
            boolean isGcpTos = !profileMismatch && profile.optBoolean("isGcpTos", profile.optBoolean("is_gcp_tos", false));

            String id = computeAccountId(email, projectId, tokenObj, rawToken);
            if (id.isEmpty()) {
                return null;
            }

            JSONObject vault = readVaultLocked(vaultFile);
            JSONArray accounts = vault.optJSONArray("accounts");
            if (accounts == null) {
                accounts = new JSONArray();
                vault.put("accounts", accounts);
            }

            long now = System.currentTimeMillis();
            String tokenSignature = tokenFingerprint(tokenObj, rawToken);
            JSONObject byToken = null;
            JSONObject byTokenEmailMatch = null;
            JSONObject byId = null;
            for (int i = 0; i < accounts.length(); i++) {
                JSONObject item = accounts.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                if (!tokenSignature.isEmpty() && tokenSignature.equals(item.optString("token_fp", ""))) {
                    if (byToken == null) {
                        byToken = item;
                    }
                    if (byTokenEmailMatch == null && !email.isEmpty()
                            && email.equalsIgnoreCase(item.optString("email", ""))) {
                        byTokenEmailMatch = item;
                    }
                }
                if (byId == null && id.equals(item.optString("id", ""))) {
                    byId = item;
                }
            }
            if (byTokenEmailMatch != null) {
                byToken = byTokenEmailMatch;
            }
            if (byToken != null && !tokenEmail.isEmpty()) {
                String existingTokenEmail = byToken.optString("email", "");
                if (!existingTokenEmail.isEmpty() && !tokenEmail.equalsIgnoreCase(existingTokenEmail)) {
                    byToken = null;
                }
            }

            if (byToken != null) {
                String existingEmail = byToken.optString("email", "");
                if (!email.isEmpty() && ((byId != null && byId != byToken)
                        || (!existingEmail.isEmpty() && !email.equalsIgnoreCase(existingEmail)))) {
                    String activeByTokenId = byToken.optString("id", id);
                    boolean vaultDirty = false;
                    if (vault.optInt("version", 0) != VAULT_VERSION) {
                        vault.put("version", VAULT_VERSION);
                        vaultDirty = true;
                    }
                    if (!activeByTokenId.equals(vault.optString("active_account_id", ""))) {
                        vault.put("active_account_id", activeByTokenId);
                        vaultDirty = true;
                    }
                    if (vaultDirty) {
                        writePrivateAtomic(vaultFile, vault.toString(2));
                    }
                    return new SyncOutcome(vault, activeByTokenId);
                }
            }

            JSONObject match = byToken != null ? byToken : byId;
            if (match == null && !email.isEmpty()) {
                for (int i = 0; i < accounts.length(); i++) {
                    JSONObject item = accounts.optJSONObject(i);
                    if (item != null && email.equalsIgnoreCase(item.optString("email", ""))
                            && item.optString("project_id", "").isEmpty()) {
                        match = item;
                        break;
                    }
                }
            }

            boolean dirty = false;
            if (match == null) {
                match = new JSONObject();
                match.put("id", id);
                match.put("added_at_ms", now);
                accounts.put(match);
                dirty = true;
            } else if (!email.isEmpty() && match.optString("id", "").startsWith("tok|") && byId == null) {
                match.put("id", id);
                dirty = true;
            }

            if (!email.isEmpty() && !email.equals(match.optString("email", ""))) {
                match.put("email", email);
                dirty = true;
            }
            if (!name.isEmpty() && !name.equals(match.optString("name", ""))) {
                match.put("name", name);
                dirty = true;
            }
            if (!avatarUrl.isEmpty() && !avatarUrl.equals(match.optString("avatar_url", ""))) {
                match.put("avatar_url", avatarUrl);
                dirty = true;
            }
            if (!tier.isEmpty() && !tier.equals(match.optString("tier", ""))) {
                match.put("tier", tier);
                dirty = true;
            }
            if (!projectId.isEmpty() && !projectId.equals(match.optString("project_id", ""))) {
                match.put("project_id", projectId);
                dirty = true;
            }
            if (!location.isEmpty() && !location.equals(match.optString("location", ""))) {
                match.put("location", location);
                dirty = true;
            }
            if (!profileMismatch && (profile.has("isGcpTos") || profile.has("is_gcp_tos"))
                    && (!match.has("is_gcp_tos") || match.optBoolean("is_gcp_tos", false) != isGcpTos)) {
                match.put("is_gcp_tos", isGcpTos);
                dirty = true;
            }
            if (!rawToken.equals(match.optString("token_json", ""))) {
                match.put("token_json", rawToken);
                dirty = true;
            }
            if (!tokenSignature.equals(match.optString("token_fp", ""))) {
                match.put("token_fp", tokenSignature);
                dirty = true;
            }
            long prevUsed = match.optLong("last_used_at_ms", 0L);
            if (dirty || now < prevUsed || (now - prevUsed) >= 60_000L) {
                match.put("last_used_at_ms", now);
                dirty = true;
            }

            String matchedId = match.optString("id", id);
            if (vault.optInt("version", 0) != VAULT_VERSION) {
                vault.put("version", VAULT_VERSION);
                dirty = true;
            }
            if (!matchedId.equals(vault.optString("active_account_id", ""))) {
                vault.put("active_account_id", matchedId);
                dirty = true;
            }
            if (dirty) {
                writePrivateAtomic(vaultFile, vault.toString(2));
            }
            return new SyncOutcome(vault, matchedId);
        } catch (Exception e) {
            Log.w(TAG, "syncCurrentAccount failed: " + e.getMessage());
            return null;
        }
    }

    private static final class SyncOutcome {
        final JSONObject vault;
        final String activeId;

        SyncOutcome(JSONObject vault, String activeId) {
            this.vault = vault;
            this.activeId = activeId;
        }
    }

    private static JSONArray listAccountsLocked(File tokenFile, File vaultFile) {
        if (vaultFile == null) {
            return new JSONArray();
        }
        try {
            JSONObject vault = readVaultLocked(vaultFile);
            return listAccountsFromVault(tokenFile, vault, null);
        } catch (Exception e) {
            Log.w(TAG, "listAccountsLocked failed: " + e.getMessage());
            return new JSONArray();
        }
    }

    private static JSONArray listAccountsFromVault(File tokenFile, JSONObject vault, String precomputedActiveId) {
        JSONArray out = new JSONArray();
        if (vault == null) {
            return out;
        }
        try {
            JSONArray raw = vault.optJSONArray("accounts");
            if (raw == null || raw.length() == 0) {
                return out;
            }
            final String activeId = (precomputedActiveId != null && !precomputedActiveId.isEmpty())
                    ? precomputedActiveId
                    : resolveActiveAccountId(tokenFile, vault);
            List<JSONObject> items = new ArrayList<>();
            for (int i = 0; i < raw.length(); i++) {
                JSONObject item = raw.optJSONObject(i);
                if (item != null && !item.optString("id", "").isEmpty()) {
                    items.add(item);
                }
            }
            Collections.sort(items, new Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject a, JSONObject b) {
                    boolean aActive = activeId.equals(a.optString("id", ""));
                    boolean bActive = activeId.equals(b.optString("id", ""));
                    if (aActive != bActive) {
                        return aActive ? -1 : 1;
                    }
                    long aLast = a.optLong("last_used_at_ms", 0L);
                    long bLast = b.optLong("last_used_at_ms", 0L);
                    if (aLast != bLast) {
                        return Long.compare(bLast, aLast);
                    }
                    return a.optString("email", "").compareToIgnoreCase(b.optString("email", ""));
                }
            });
            long nowMs = System.currentTimeMillis();
            String bestAvailableId = resolveBestAvailableId(items, activeId, nowMs);
            for (JSONObject item : items) {
                out.put(toPublicAccount(item, activeId, nowMs, bestAvailableId));
            }
        } catch (Exception e) {
            Log.w(TAG, "listAccountsLocked failed: " + e.getMessage());
        }
        return out;
    }

    private static String resolveActiveAccountId(File tokenFile, JSONObject vault) {
        String currentRaw = readActiveTokenText(tokenFile);
        if (!isValidTokenJson(currentRaw)) {
            return vault.optString("active_account_id", "");
        }
        JSONObject currentObj = parseJsonObjectSafe(currentRaw);
        String currentFp = tokenFingerprint(currentObj, currentRaw);
        String tokenEmail = extractTokenEmail(currentObj);
        JSONArray accounts = vault.optJSONArray("accounts");
        if (accounts != null) {
            String fpFallbackId = "";
            String emailFallbackId = "";
            for (int i = 0; i < accounts.length(); i++) {
                JSONObject item = accounts.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                String itemId = item.optString("id", "");
                if (itemId.isEmpty()) {
                    continue;
                }
                String itemEmail = item.optString("email", "");
                boolean emailMatches = !tokenEmail.isEmpty() && tokenEmail.equalsIgnoreCase(itemEmail);
                boolean emailContradicts = !tokenEmail.isEmpty() && !itemEmail.isEmpty()
                        && !tokenEmail.equalsIgnoreCase(itemEmail);
                boolean fpMatches = !currentFp.isEmpty() && currentFp.equals(item.optString("token_fp", ""));
                if (fpMatches && emailMatches) {
                    return itemId;
                }
                if (fpMatches && !emailContradicts && fpFallbackId.isEmpty()) {
                    fpFallbackId = itemId;
                }
                if (emailMatches && emailFallbackId.isEmpty()) {
                    emailFallbackId = itemId;
                }
            }
            if (!fpFallbackId.isEmpty()) {
                return fpFallbackId;
            }
            if (!emailFallbackId.isEmpty()) {
                return emailFallbackId;
            }
        }
        return vault.optString("active_account_id", "");
    }

    private static JSONObject toPublicAccount(JSONObject item, String activeId,
                                              long nowMs, String bestAvailableId) throws Exception {
        JSONObject pub = new JSONObject();
        String id = item.optString("id", "");
        long quotaUntil = item.optLong("quota_limited_until_ms", 0L);
        boolean active = !id.isEmpty() && id.equals(activeId);
        double effective = computeEffectiveRemaining(item, nowMs);
        pub.put("id", id);
        pub.put("email", item.optString("email", ""));
        pub.put("name", item.optString("name", ""));
        pub.put("avatarUrl", item.optString("avatar_url", ""));
        pub.put("tier", item.optString("tier", ""));
        pub.put("projectId", item.optString("project_id", ""));
        pub.put("location", item.optString("location", ""));
        pub.put("isGcpTos", item.optBoolean("is_gcp_tos", false));
        pub.put("addedAtMs", item.optLong("added_at_ms", 0L));
        pub.put("lastUsedAtMs", item.optLong("last_used_at_ms", 0L));
        pub.put("quotaLimitedUntilMs", quotaUntil);
        pub.put("quotaResetWatchMs", item.optLong("quota_reset_watch_ms", 0L));
        pub.put("quotaResetLabel", item.optString("quota_reset_label", ""));
        pub.put("lastErrorCode", item.optString("last_error_code", ""));
        pub.put("healthy", quotaUntil <= nowMs && (effective < 0.0d || effective > 0.0d));
        pub.put("active", active);
        pub.put("bestAvailable", !active && !id.isEmpty() && id.equals(bestAvailableId));
        JSONObject rawSnap = item.optJSONObject("quota_snapshot");
        if (rawSnap != null || effective >= 0.0d) {
            JSONObject pubSnap = new JSONObject();
            pubSnap.put("buckets", buildPublicBuckets(rawSnap, nowMs));
            pubSnap.put("effectiveRemaining", effective);
            pubSnap.put("earliestResetAtMs", computeEarliestActiveResetMs(item, rawSnap, nowMs));
            pubSnap.put("updatedAtMs", rawSnap != null ? rawSnap.optLong("updatedAtMs", 0L) : 0L);
            pub.put("quotaSnapshot", pubSnap);
        }
        return pub;
    }

    private static JSONArray buildPublicBuckets(JSONObject snap, long nowMs) throws Exception {
        JSONArray out = new JSONArray();
        if (snap == null) {
            return out;
        }
        JSONArray buckets = snap.optJSONArray("buckets");
        if (buckets == null) {
            return out;
        }
        for (int i = 0; i < buckets.length(); i++) {
            JSONObject b = buckets.optJSONObject(i);
            if (b == null) {
                continue;
            }
            double rem = optDoubleOr(b, "remainingFraction", -1.0d);
            if (Double.isNaN(rem) || Double.isInfinite(rem) || rem < 0.0d) {
                continue;
            }
            long resetAt = Math.max(0L, b.optLong("resetAtMs", 0L));
            double eff = (resetAt > 0L && resetAt <= nowMs) ? 1.0d : clampUnit(rem);
            JSONObject copy = new JSONObject();
            copy.put("label", b.optString("label", ""));
            copy.put("window", b.optString("window", ""));
            copy.put("remainingFraction", eff);
            copy.put("resetAtMs", resetAt > nowMs ? resetAt : 0L);
            out.put(copy);
        }
        return out;
    }

    private static long computeEarliestActiveResetMs(JSONObject item, JSONObject snap, long nowMs) {
        long earliest = Long.MAX_VALUE;
        long cooldown = item.optLong("quota_limited_until_ms", 0L);
        if (cooldown > nowMs) {
            earliest = cooldown;
        }
        if (snap != null) {
            JSONArray buckets = snap.optJSONArray("buckets");
            if (buckets != null) {
                for (int i = 0; i < buckets.length(); i++) {
                    JSONObject b = buckets.optJSONObject(i);
                    if (b == null) {
                        continue;
                    }
                    long resetAt = b.optLong("resetAtMs", 0L);
                    if (resetAt > nowMs && resetAt < earliest) {
                        earliest = resetAt;
                    }
                }
            }
            long snapReset = snap.optLong("earliestResetAtMs", 0L);
            if (snapReset > nowMs && snapReset < earliest) {
                earliest = snapReset;
            }
        }
        return earliest == Long.MAX_VALUE ? 0L : earliest;
    }

    private static String resolveBestAvailableId(List<JSONObject> items, String activeId, long nowMs) {
        if (items == null || items.size() < 2) {
            return "";
        }
        JSONObject activeItem = null;
        for (JSONObject item : items) {
            if (activeId.equals(item.optString("id", ""))) {
                activeItem = item;
                break;
            }
        }
        JSONObject candidate = pickBestHealthyAlternative(items, activeId, nowMs);
        if (candidate == null) {
            return "";
        }
        double candEff = computeEffectiveRemaining(candidate, nowMs);
        if (activeItem == null) {
            return candidate.optString("id", "");
        }
        long activeCooldown = activeItem.optLong("quota_limited_until_ms", 0L);
        double activeEff = computeEffectiveRemaining(activeItem, nowMs);
        boolean activeUnhealthyOrLow = (activeCooldown > nowMs)
                || (activeEff >= 0.0d && activeEff < 0.25d);
        if (activeUnhealthyOrLow) {
            return candidate.optString("id", "");
        }
        if (candEff >= 0.0d && (activeEff < 0.0d || candEff > activeEff + 1e-6d)) {
            return candidate.optString("id", "");
        }
        return "";
    }

    private static JSONObject pickBestHealthyAlternative(List<JSONObject> items, String activeId, long nowMs) {
        JSONObject best = null;
        double bestScore = -2.0d;
        for (JSONObject item : items) {
            if (item == null) {
                continue;
            }
            String id = item.optString("id", "");
            if (id.isEmpty() || id.equals(activeId)) {
                continue;
            }
            if (!isValidTokenJson(item.optString("token_json", ""))) {
                continue;
            }
            long until = item.optLong("quota_limited_until_ms", 0L);
            if (until > nowMs) {
                continue;
            }
            double eff = computeEffectiveRemaining(item, nowMs);
            if (eff >= 0.0d && eff <= 0.001d) {
                continue;
            }
            // Known positive quota > unknown (-1.0 maps to rank 0.0) so exhausted candidates lose.
            double rankScore = eff >= 0.0d ? (1.0d + eff) : 0.0d;
            if (best == null
                    || rankScore > bestScore + 1e-6d
                    || (Math.abs(rankScore - bestScore) <= 1e-6d
                            && item.optLong("last_used_at_ms", 0L) > best.optLong("last_used_at_ms", 0L))) {
                best = item;
                bestScore = rankScore;
            }
        }
        return best;
    }

    private static JSONObject sanitizeQuotaSnapshot(JSONObject raw, long nowMs) throws Exception {
        if (raw == null) {
            return null;
        }
        JSONArray cleanBuckets = new JSONArray();
        double minRem = 2.0d;
        long earliestReset = Long.MAX_VALUE;
        JSONArray rawBuckets = raw.optJSONArray("buckets");
        if (rawBuckets != null) {
            for (int i = 0; i < rawBuckets.length() && cleanBuckets.length() < MAX_QUOTA_BUCKETS; i++) {
                JSONObject b = rawBuckets.optJSONObject(i);
                if (b == null) {
                    continue;
                }
                double rem = optDoubleOr(b, "remainingFraction", -1.0d);
                if (Double.isNaN(rem) || Double.isInfinite(rem) || rem < 0.0d) {
                    continue;
                }
                double clamped = clampUnit(rem);
                long resetAt = Math.max(0L, b.optLong("resetAtMs", 0L));
                String window = truncateText(b.optString("window", ""), 32);
                String label = truncateText(firstNonEmpty(b.optString("label", ""), window, "Quota"), 64);
                JSONObject cb = new JSONObject();
                cb.put("label", label);
                cb.put("window", window);
                cb.put("remainingFraction", clamped);
                cb.put("resetAtMs", resetAt);
                cleanBuckets.put(cb);
                if (clamped < minRem) {
                    minRem = clamped;
                }
                if (resetAt > nowMs && resetAt < earliestReset) {
                    earliestReset = resetAt;
                }
            }
        }
        double directMin = optDoubleOr(raw, "minRemainingFraction", -1.0d);
        if (cleanBuckets.length() == 0 && (Double.isNaN(directMin) || Double.isInfinite(directMin) || directMin < 0.0d)) {
            return null;
        }
        double resolvedMin = (cleanBuckets.length() > 0) ? minRem : clampUnit(directMin);
        long rawEarliest = Math.max(0L, raw.optLong("earliestResetAtMs", 0L));
        long resolvedReset = earliestReset != Long.MAX_VALUE ? earliestReset : rawEarliest;
        long updatedAt = raw.optLong("updatedAtMs", nowMs);
        if (updatedAt <= 0L) {
            updatedAt = nowMs;
        }
        JSONObject out = new JSONObject();
        out.put("updatedAtMs", updatedAt);
        out.put("minRemainingFraction", resolvedMin);
        out.put("earliestResetAtMs", resolvedReset);
        out.put("source", truncateText(raw.optString("source", ""), 24));
        out.put("buckets", cleanBuckets);
        return out;
    }

    private static long findExhaustedResetAtMs(JSONObject snap, long nowMs) {
        if (snap == null) {
            return 0L;
        }
        long earliest = Long.MAX_VALUE;
        JSONArray buckets = snap.optJSONArray("buckets");
        if (buckets != null) {
            for (int i = 0; i < buckets.length(); i++) {
                JSONObject b = buckets.optJSONObject(i);
                if (b == null) {
                    continue;
                }
                double rem = optDoubleOr(b, "remainingFraction", -1.0d);
                long resetAt = b.optLong("resetAtMs", 0L);
                if (rem >= 0.0d && rem <= 0.01d && resetAt > nowMs && resetAt < earliest) {
                    earliest = resetAt;
                }
            }
        }
        return earliest == Long.MAX_VALUE ? 0L : earliest;
    }

    private static void applySnapshotQuotaWatchLocked(JSONObject item, JSONObject snap, long nowMs) throws Exception {
        JSONArray buckets = snap.optJSONArray("buckets");
        long exhaustedResetMs = Long.MAX_VALUE;
        String exhaustedLabel = "";
        boolean sawBucket = false;
        boolean allExhausted = true;
        if (buckets != null) {
            for (int i = 0; i < buckets.length(); i++) {
                JSONObject b = buckets.optJSONObject(i);
                if (b == null) {
                    continue;
                }
                double rem = optDoubleOr(b, "remainingFraction", -1.0d);
                if (rem < 0.0d) {
                    continue;
                }
                sawBucket = true;
                if (rem > 0.01d) {
                    allExhausted = false;
                } else {
                    long resetAt = b.optLong("resetAtMs", 0L);
                    if (resetAt > nowMs && resetAt < exhaustedResetMs) {
                        exhaustedResetMs = resetAt;
                        exhaustedLabel = b.optString("label", "Quota");
                    }
                }
            }
        }
        if (exhaustedResetMs != Long.MAX_VALUE) {
            item.put("quota_reset_watch_ms", exhaustedResetMs);
            item.put("quota_reset_label", truncateText(exhaustedLabel, 64));
            if (sawBucket && allExhausted) {
                long curLimit = item.optLong("quota_limited_until_ms", 0L);
                if (exhaustedResetMs > curLimit) {
                    item.put("quota_limited_until_ms", exhaustedResetMs);
                }
            }
        } else if ("summary".equals(snap.optString("source", ""))
                && optDoubleOr(snap, "minRemainingFraction", 0.0d) > 0.05d) {
            long updatedAt = snap.optLong("updatedAtMs", nowMs);
            if (updatedAt > item.optLong("last_error_at_ms", 0L) + 10_000L) {
                item.put("quota_limited_until_ms", 0L);
                item.put("quota_reset_watch_ms", 0L);
            }
        }
    }

    /** Collects accounts whose armed quota reset timestamp has elapsed, deduplicating via {@code quota_reset_notified_at_ms}. */
    public static List<ResetDue> collectDueQuotaResets(File vaultFile, long nowMs) {
        List<ResetDue> due = new ArrayList<>();
        if (vaultFile == null) {
            return due;
        }
        synchronized (LOCK) {
            try (VaultFileLock vaultLock = acquireVaultFileLock(vaultFile)) {
                if (vaultLock == null) {
                    // no-op: satisfies -Xlint:try
                }
                try {
                    JSONObject vault = readVaultLocked(vaultFile);
                JSONArray accounts = vault.optJSONArray("accounts");
                if (accounts == null || accounts.length() == 0) {
                    return due;
                }
                boolean dirty = false;
                for (int i = 0; i < accounts.length(); i++) {
                    JSONObject item = accounts.optJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    String id = item.optString("id", "");
                    long watchMs = item.optLong("quota_reset_watch_ms", 0L);
                    long notifiedAt = item.optLong("quota_reset_notified_at_ms", 0L);
                    long limitedUntil = item.optLong("quota_limited_until_ms", 0L);
                    if (limitedUntil > 0L && limitedUntil <= nowMs) {
                        item.put("quota_limited_until_ms", 0L);
                        dirty = true;
                    }
                    if (watchMs > 0L && watchMs <= nowMs) {
                        if (!id.isEmpty() && notifiedAt < watchMs) {
                            String label = item.optString("quota_reset_label", "Quota");
                            if (label.isEmpty()) {
                                label = "Quota";
                            }
                            due.add(new ResetDue(
                                    id,
                                    item.optString("email", ""),
                                    item.optString("name", ""),
                                    label,
                                    watchMs));
                            item.put("quota_reset_notified_at_ms", watchMs);
                        }
                        long nextReset = findExhaustedResetAtMs(item.optJSONObject("quota_snapshot"), nowMs);
                        item.put("quota_reset_watch_ms", nextReset);
                        dirty = true;
                    }
                }
                if (dirty) {
                    writePrivateAtomic(vaultFile, vault.toString(2));
                }
            } catch (Exception e) {
                Log.w(TAG, "collectDueQuotaResets failed: " + e.getMessage());
            }
            }
        }
        return due;
    }

    /** Returns the earliest future armed quota reset timestamp across all accounts, or 0 if none. */
    public static long findNextQuotaResetAtMs(File vaultFile, long nowMs) {
        if (vaultFile == null) {
            return 0L;
        }
        synchronized (LOCK) {
            try (VaultFileLock vaultLock = acquireVaultFileLock(vaultFile)) {
                if (vaultLock == null) {
                    // no-op: satisfies -Xlint:try
                }
                long earliest = Long.MAX_VALUE;
                try {
                    JSONObject vault = readVaultLocked(vaultFile);
                JSONArray accounts = vault.optJSONArray("accounts");
                if (accounts == null) {
                    return 0L;
                }
                for (int i = 0; i < accounts.length(); i++) {
                    JSONObject item = accounts.optJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    long watchMs = item.optLong("quota_reset_watch_ms", 0L);
                    long notifiedAt = item.optLong("quota_reset_notified_at_ms", 0L);
                    if (watchMs > nowMs && notifiedAt < watchMs && watchMs < earliest) {
                        earliest = watchMs;
                    }
                }
            } catch (Exception ignored) {
            }
            return earliest == Long.MAX_VALUE ? 0L : earliest;
            }
        }
    }

    private static double clampUnit(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return 0.0d;
        }
        return Math.max(0.0d, Math.min(1.0d, v));
    }

    private static double optDoubleOr(JSONObject obj, String key, double fallback) {
        if (obj == null || key == null || !obj.has(key) || obj.isNull(key)) {
            return fallback;
        }
        Object raw = obj.opt(key);
        if (raw instanceof Number) {
            return ((Number) raw).doubleValue();
        }
        if (raw instanceof String) {
            try {
                return Double.parseDouble(((String) raw).trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static String truncateText(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private static JSONObject readVaultLocked(File file) {
        String raw = readFileTextBounded(file);
        if (raw != null && !raw.trim().isEmpty()) {
            try {
                JSONObject obj = new JSONObject(raw);
                if (obj.optJSONArray("accounts") != null) {
                    return obj;
                }
            } catch (Exception ignored) {
            }
        }
        JSONObject empty = new JSONObject();
        try {
            empty.put("version", VAULT_VERSION);
            empty.put("accounts", new JSONArray());
            empty.put("active_account_id", "");
        } catch (Exception ignored) {
        }
        return empty;
    }

    private static String readFileTextBounded(File file) {
        if (file == null || !file.isFile() || file.length() == 0 || file.length() > MAX_FILE_BYTES) {
            return null;
        }
        try (FileInputStream in = new FileInputStream(file)) {
            return new String(IoUtil.readAllBytes(in), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean writePrivateAtomic(File target, String content) {
        if (target == null || content == null) {
            return false;
        }
        File dir = target.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            return false;
        }
        File tmp = new File(dir, target.getName() + ".tmp");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
                fos.flush();
                fos.getFD().sync();
            }
            try {
                Os.chmod(tmp.getAbsolutePath(), 0600);
            } catch (Throwable ignored) {
            }
            if (!tmp.renameTo(target)) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
                if (!tmp.renameTo(target)) {
                    return false;
                }
            }
            try {
                Os.chmod(target.getAbsolutePath(), 0600);
            } catch (Throwable ignored) {
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "writePrivateAtomic failed for " + target + ": " + e.getMessage());
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
    }

    private static String readActiveTokenText(File legacyTokenFile) {
        if (legacyTokenFile == null) {
            return null;
        }
        File unified = OAuthTokenStore.unifiedTokenFile(legacyTokenFile);
        File flag = OAuthTokenStore.unifiedSessionFlagFile(legacyTokenFile);
        if (flag != null && flag.exists()) {
            String unifiedRaw = readFileTextBounded(unified);
            if (isValidTokenJson(unifiedRaw)) {
                return unifiedRaw;
            }
            String legacyRaw = readFileTextBounded(legacyTokenFile);
            if (isValidTokenJson(legacyRaw)) {
                return legacyRaw;
            }
            return unifiedRaw;
        }
        String legacyRaw = readFileTextBounded(legacyTokenFile);
        if (isValidTokenJson(legacyRaw)) {
            return legacyRaw;
        }
        String unifiedRaw = readFileTextBounded(unified);
        if (isValidTokenJson(unifiedRaw)) {
            return unifiedRaw;
        }
        return legacyRaw;
    }

    private static boolean writeActiveTokenAtomic(File legacyTokenFile, String tokenPayload) {
        if (legacyTokenFile == null || tokenPayload == null) {
            return false;
        }
        JSONObject tokenObj = parseJsonObjectSafe(tokenPayload);
        boolean isUnified = tokenObj.optBoolean("unified", false);
        File unifiedFile = OAuthTokenStore.unifiedTokenFile(legacyTokenFile);
        File flagFile = OAuthTokenStore.unifiedSessionFlagFile(legacyTokenFile);
        if (isUnified) {
            if (!writePrivateAtomic(unifiedFile, tokenPayload)) {
                return false;
            }
            if (!writePrivateAtomic(flagFile, "")) {
                return false;
            }
            deleteQuietly(legacyTokenFile);
            return true;
        }
        if (!writePrivateAtomic(legacyTokenFile, tokenPayload)) {
            return false;
        }
        deleteQuietly(flagFile);
        deleteQuietly(unifiedFile);
        return true;
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    private static String extractTokenEmail(JSONObject tokenObj) {
        if (tokenObj == null) {
            return "";
        }
        return firstNonEmpty(tokenObj.optString("id_token_email", ""));
    }

    private static boolean isValidTokenJson(String raw) {
        return raw != null && !raw.trim().isEmpty() && !OAuthTokenStore.isNullOrBlankToken(raw);
    }

    private static String computeAccountId(String email, String projectId, JSONObject tokenObj, String rawToken) {
        String cleanEmail = email != null ? email.trim().toLowerCase(Locale.US) : "";
        String cleanProj = projectId != null ? projectId.trim() : "";
        if (!cleanEmail.isEmpty()) {
            return cleanProj.isEmpty() ? cleanEmail : (cleanEmail + "|" + cleanProj);
        }
        String fp = tokenFingerprint(tokenObj, rawToken);
        return fp.isEmpty() ? "" : ("tok|" + fp.substring(0, Math.min(16, fp.length())));
    }

    private static String tokenFingerprint(JSONObject tokenObj, String rawToken) {
        String seed = "";
        if (tokenObj != null) {
            JSONObject inner = tokenObj.optJSONObject("token");
            if (inner != null) {
                seed = firstNonEmpty(inner.optString("refresh_token", ""),
                        inner.optString("access_token", ""),
                        inner.optString("id_token", ""));
            }
            if (seed.isEmpty()) {
                seed = firstNonEmpty(tokenObj.optString("refresh_token", ""),
                        tokenObj.optString("access_token", ""),
                        tokenObj.optString("token", ""));
            }
        }
        if (seed.isEmpty() && rawToken != null) {
            seed = rawToken.trim();
        }
        if (seed.isEmpty()) {
            return "";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(seed.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(dig.length * 2);
            for (byte b : dig) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(seed.hashCode());
        }
    }

    private static JSONObject parseJsonObjectSafe(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return new JSONObject();
        }
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static String firstNonEmpty(String... candidates) {
        if (candidates == null) {
            return "";
        }
        for (String c : candidates) {
            if (c != null && !c.trim().isEmpty()) {
                return c.trim();
            }
        }
        return "";
    }
}

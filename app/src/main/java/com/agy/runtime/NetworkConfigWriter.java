package com.agy.runtime;

import android.content.Context;
import android.util.Log;

import com.agy.net.DnsCollector;
import com.agy.util.AtomicFileWriter;
import com.agy.util.IoUtil;

import java.io.File;
import java.io.FileInputStream;
import java.util.Arrays;
import java.util.List;

/**
 * The core reads "etc//resolv.conf" and "etc//hosts" (cwd = getFilesDir()).
 * Android has no /etc/resolv.conf, so materialize both atomically.
 */
public final class NetworkConfigWriter {

    private static final String TAG = "NetworkConfigWriter";
    private static final List<String> FALLBACK_DNS = Arrays.asList("1.1.1.1", "8.8.8.8");
    public static final String HOSTS_CONTENT =
            "127.0.0.1 localhost localhost.localdomain\n"
                    + "::1 localhost ip6-localhost ip6-loopback\n";
    private static volatile String lastResolvContent = null;

    private NetworkConfigWriter() {
    }

    /** Formats resolv.conf without `rotate` so active/VPN DNS stays primary. */
    public static String formatResolvConf(List<String> dnsServers) {
        StringBuilder resolv = new StringBuilder();
        resolv.append("options timeout:2 attempts:3\n");
        if (dnsServers != null) {
            for (String ip : dnsServers) {
                if (ip != null && !ip.trim().isEmpty()) {
                    resolv.append("nameserver ").append(ip.trim()).append('\n');
                }
            }
        }
        return resolv.toString();
    }

    public static boolean hasNameserver(String resolvContent) {
        if (resolvContent == null || resolvContent.isEmpty()) {
            return false;
        }
        String[] lines = resolvContent.split("\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("nameserver")) {
                String rest = trimmed.substring("nameserver".length()).trim();
                if (!rest.isEmpty()) {
                    return true;
                }
            }
        }
        return false;
    }

    public static String resolveResolvContent(List<String> dnsServers, String previousContent) {
        String candidate = formatResolvConf(dnsServers);
        if (hasNameserver(candidate)) {
            return candidate;
        }
        if (hasNameserver(previousContent)) {
            return previousContent;
        }
        return formatResolvConf(FALLBACK_DNS);
    }

    public static synchronized void write(Context appContext) {
        File etc = new File(appContext.getFilesDir(), "etc");
        if (!etc.exists() && !etc.mkdirs()) {
            Log.w(TAG, "cannot create " + etc);
            return;
        }
        File resolvFile = new File(etc, "resolv.conf");
        File hostsFile = new File(etc, "hosts");
        String prev = lastResolvContent;
        if (prev == null && resolvFile.isFile()) {
            try (FileInputStream in = new FileInputStream(resolvFile)) {
                prev = IoUtil.readAll(in, "UTF-8");
            } catch (Exception ignored) {
            }
        }
        String resolvContent = resolveResolvContent(DnsCollector.collectDnsServers(appContext), prev);
        if (resolvContent.equals(prev)
                && resolvFile.isFile()
                && hostsFile.isFile()
                && hostsFile.length() > 0) {
            lastResolvContent = resolvContent;
            return;
        }
        AtomicFileWriter.writeText(resolvFile, resolvContent);
        if (!hostsFile.isFile() || hostsFile.length() == 0) {
            AtomicFileWriter.writeText(hostsFile, HOSTS_CONTENT);
        }
        lastResolvContent = resolvContent;
    }
}

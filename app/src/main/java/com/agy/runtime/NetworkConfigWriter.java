package com.agy.runtime;

import android.content.Context;
import android.util.Log;

import com.agy.net.DnsCollector;
import com.agy.util.AtomicFileWriter;

import java.io.File;
import java.util.List;

/**
 * The core reads "etc//resolv.conf" and "etc//hosts" (cwd = getFilesDir()).
 * Android has no /etc/resolv.conf, so materialize both atomically.
 */
public final class NetworkConfigWriter {

    private static final String TAG = "NetworkConfigWriter";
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

    public static synchronized void write(Context appContext) {
        File etc = new File(appContext.getFilesDir(), "etc");
        if (!etc.exists() && !etc.mkdirs()) {
            Log.w(TAG, "cannot create " + etc);
            return;
        }
        String resolvContent = formatResolvConf(DnsCollector.collectDnsServers(appContext));
        File resolvFile = new File(etc, "resolv.conf");
        File hostsFile = new File(etc, "hosts");
        if (resolvContent.equals(lastResolvContent)
                && resolvFile.isFile()
                && hostsFile.isFile()
                && hostsFile.length() > 0) {
            return;
        }
        AtomicFileWriter.writeText(resolvFile, resolvContent);
        if (!hostsFile.isFile() || hostsFile.length() == 0) {
            AtomicFileWriter.writeText(hostsFile, HOSTS_CONTENT);
        }
        lastResolvContent = resolvContent;
    }
}

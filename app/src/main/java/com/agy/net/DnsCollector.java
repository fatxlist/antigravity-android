package com.agy.net;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Log;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Collects DNS servers prioritizing the active network (and avoiding mixing
 * underlying carrier/Wi-Fi resolvers when the active network or VPN already
 * provides valid DNS), IPv4 ordered before IPv6 and de-duplicated.
 * Falls back to 1.1.1.1 / 8.8.8.8 / 9.9.9.9 when nothing is visible.
 */
public final class DnsCollector {

    private static final String TAG = "DnsCollector";

    private DnsCollector() {
    }

    public static List<String> collectDnsServers(Context context) {
        List<String> ipv4 = new ArrayList<>();
        List<String> ipv6 = new ArrayList<>();
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network active = cm.getActiveNetwork();
                boolean activeHasVpn = false;
                if (active != null) {
                    addDns(ipv4, ipv6, cm.getLinkProperties(active));
                    try {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                        activeHasVpn = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
                    } catch (Throwable ignored) {
                    }
                }
                // Only fall back to scanning all networks if active yielded nothing
                // (prevents mixing carrier DNS into Tailscale/WireGuard VPN sessions).
                if (ipv4.isEmpty() && ipv6.isEmpty() && !activeHasVpn) {
                    for (Network network : cm.getAllNetworks()) {
                        addDns(ipv4, ipv6, cm.getLinkProperties(network));
                    }
                }
            }
        } catch (SecurityException e) {
            Log.w(TAG, "ACCESS_NETWORK_STATE missing; using fallback DNS", e);
        } catch (Exception e) {
            Log.w(TAG, "DNS discovery failed", e);
        }
        return finalizeDnsOrder(ipv4, ipv6);
    }

    /** Pure-JVM testable filter/ordering helper for DNS server lists. */
    public static List<String> filterAndOrderDns(List<String> rawIps) {
        List<String> ipv4 = new ArrayList<>();
        List<String> ipv6 = new ArrayList<>();
        if (rawIps != null) {
            for (String raw : rawIps) {
                if (isUsableDnsIp(raw)) {
                    if (raw.indexOf(':') >= 0) {
                        if (!ipv6.contains(raw)) {
                            ipv6.add(raw);
                        }
                    } else if (!ipv4.contains(raw)) {
                        ipv4.add(raw);
                    }
                }
            }
        }
        return finalizeDnsOrder(ipv4, ipv6);
    }

    private static List<String> finalizeDnsOrder(List<String> ipv4, List<String> ipv6) {
        List<String> servers = new ArrayList<>(ipv4.size() + ipv6.size());
        servers.addAll(ipv4);
        servers.addAll(ipv6);
        if (servers.isEmpty()) {
            Collections.addAll(servers, "1.1.1.1", "8.8.8.8", "9.9.9.9");
        }
        return servers;
    }

    public static boolean isUsableDnsIp(String ip) {
        if (ip == null) {
            return false;
        }
        String trimmed = ip.trim();
        if (trimmed.isEmpty() || trimmed.indexOf('%') >= 0) {
            return false;
        }
        return !"0.0.0.0".equals(trimmed)
                && !"::".equals(trimmed)
                && !"127.0.0.1".equals(trimmed)
                && !"::1".equals(trimmed);
    }

    private static void addDns(List<String> ipv4, List<String> ipv6, LinkProperties link) {
        if (link == null) {
            return;
        }
        for (InetAddress addr : link.getDnsServers()) {
            if (addr == null) {
                continue;
            }
            String ip = addr.getHostAddress();
            if (!isUsableDnsIp(ip)) {
                continue;
            }
            if (addr instanceof Inet4Address) {
                if (!ipv4.contains(ip)) {
                    ipv4.add(ip);
                }
            } else if (addr instanceof Inet6Address) {
                if (!ipv6.contains(ip)) {
                    ipv6.add(ip);
                }
            }
        }
    }
}

package com.agy.runtime;

import android.content.Context;

import com.agy.net.NetworkMonitor;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Owns the single network monitor for the process with debounced async DNS sync. */
public final class NetworkMonitorHolder {

    private static final long DNS_WRITE_DEBOUNCE_MS = 500L;
    private static final CopyOnWriteArrayList<Runnable> NETWORK_CHANGE_LISTENERS =
            new CopyOnWriteArrayList<>();

    private final Context appContext;
    private final Runnable onNetworkChanged;
    private ScheduledExecutorService dnsExecutor;
    private NetworkMonitor monitor;
    private ScheduledFuture<?> pendingWrite;

    public NetworkMonitorHolder(Context context) {
        this(context, null);
    }

    public NetworkMonitorHolder(Context context, Runnable onNetworkChanged) {
        this.appContext = context.getApplicationContext();
        this.onNetworkChanged = onNetworkChanged;
    }

    /** Registers a process-wide listener notified after debounced network changes. */
    public static void addNetworkChangeListener(Runnable listener) {
        if (listener != null) {
            NETWORK_CHANGE_LISTENERS.addIfAbsent(listener);
        }
    }

    /** Unregisters a process-wide network change listener. */
    public static void removeNetworkChangeListener(Runnable listener) {
        if (listener != null) {
            NETWORK_CHANGE_LISTENERS.remove(listener);
        }
    }

    private ScheduledExecutorService ensureExecutorLocked() {
        if (dnsExecutor == null || dnsExecutor.isShutdown()) {
            dnsExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "AgyDnsSync");
                t.setDaemon(true);
                return t;
            });
        }
        return dnsExecutor;
    }

    /** Registers the default-network callback once; refreshes DNS on changes and notifies recovery listeners. */
    public synchronized void start() {
        ensureExecutorLocked();
        if (monitor == null) {
            monitor = new NetworkMonitor(
                    appContext,
                    new NetworkMonitor.Listener() {
                        @Override
                        public void onNetworkChanged() {
                            scheduleDnsWrite();
                        }
                    },
                    new NetworkMonitor.RecoveryListener() {
                        @Override
                        public void onNetworkRecovered() {
                            triggerImmediateRecovery();
                        }
                    });
        }
        monitor.register();
    }

    private synchronized void scheduleDnsWrite() {
        if (pendingWrite != null) {
            pendingWrite.cancel(false);
        }
        pendingWrite = ensureExecutorLocked().schedule(new Runnable() {
            @Override
            public void run() {
                NetworkConfigWriter.write(appContext);
                if (onNetworkChanged != null) {
                    try {
                        onNetworkChanged.run();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, DNS_WRITE_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
    }

    private synchronized void triggerImmediateRecovery() {
        if (pendingWrite != null) {
            pendingWrite.cancel(false);
            pendingWrite = null;
        }
        ensureExecutorLocked().execute(new Runnable() {
            @Override
            public void run() {
                NetworkConfigWriter.write(appContext);
                for (Runnable listener : NETWORK_CHANGE_LISTENERS) {
                    try {
                        listener.run();
                    } catch (Throwable ignored) {
                    }
                }
                com.agy.core.McpHealthMonitor.triggerRecovery(appContext, true);
                com.agy.core.CoreIpc.broadcastNetworkRecovered(appContext);
            }
        });
    }

    /** Safe to call on teardown, repeatedly. */
    public synchronized void unregister() {
        if (pendingWrite != null) {
            pendingWrite.cancel(false);
            pendingWrite = null;
        }
        if (monitor != null) {
            monitor.unregister();
        }
        if (dnsExecutor != null) {
            dnsExecutor.shutdownNow();
            dnsExecutor = null;
        }
    }
}

package com.agy.ui.lifecycle;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;

import com.agy.core.CoreIpc;
import com.agy.core.VoiceForegroundService;

/** Manages internal CoreIpc broadcast registration and state synchronization for MainActivity. */
public final class CoreIpcCoordinator {

    public interface Listener {
        boolean isDestroying();
        boolean isResumed();
        void onCoreStateChanged();
        void onVoiceStateChanged(boolean active, boolean muted);
        void onNativeAgentState(String conversationId, boolean finished);
        void onNetworkRecovered();
        void onOpenExternalUrl(String url);
    }

    private final Listener listener;
    private BroadcastReceiver coreIpcReceiver;
    private boolean lastNotifiedVoiceActive = false;
    private boolean lastNotifiedVoiceMuted = false;

    public CoreIpcCoordinator(Listener listener) {
        this.listener = listener;
    }

    public void register(Context context) {
        if (context == null || coreIpcReceiver != null) {
            return;
        }
        coreIpcReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (intent == null || listener == null || listener.isDestroying()) {
                    return;
                }
                String action = intent.getAction();
                if (CoreIpc.ACTION_CORE_STATE_CHANGED.equals(action)) {
                    CoreIpc.CoreStateSnapshot snap = CoreIpc.applyStateIntent(intent);
                    if (snap != null && (snap.voiceActive != lastNotifiedVoiceActive
                            || snap.voiceMuted != lastNotifiedVoiceMuted)) {
                        lastNotifiedVoiceActive = snap.voiceActive;
                        lastNotifiedVoiceMuted = snap.voiceMuted;
                        listener.onVoiceStateChanged(snap.voiceActive, snap.voiceMuted);
                    }
                    listener.onCoreStateChanged();
                } else if (CoreIpc.ACTION_NATIVE_AGENT_STATE.equals(action)) {
                    String convId = intent.getStringExtra(CoreIpc.EXTRA_CONVERSATION_ID);
                    boolean finished = intent.getBooleanExtra(CoreIpc.EXTRA_FINISHED, false);
                    CoreIpc.recordUiFinished(convId, finished);
                    listener.onNativeAgentState(convId, finished);
                } else if (CoreIpc.ACTION_ACTIVE_AGENTS_CHANGED.equals(action)) {
                    boolean hasActive = intent.getBooleanExtra(CoreIpc.EXTRA_HAS_ACTIVE_AGENTS, false);
                    CoreIpc.setCachedHasActiveAgents(hasActive);
                } else if (CoreIpc.ACTION_NETWORK_RECOVERED.equals(action)) {
                    listener.onNetworkRecovered();
                } else if (CoreIpc.ACTION_OPEN_EXTERNAL_URL.equals(action)) {
                    String url = intent.getStringExtra(CoreIpc.EXTRA_URL);
                    if (listener.isResumed() && !listener.isDestroying() && url != null && !url.isEmpty()) {
                        listener.onOpenExternalUrl(url);
                    }
                } else if (VoiceForegroundService.ACTION_VOICE_STATE_CHANGED.equals(action)) {
                    boolean active = intent.getBooleanExtra(VoiceForegroundService.EXTRA_ACTIVE, false);
                    boolean muted = intent.getBooleanExtra(VoiceForegroundService.EXTRA_MUTED, false);
                    VoiceForegroundService.syncClientState(active, muted);
                    lastNotifiedVoiceActive = active;
                    lastNotifiedVoiceMuted = muted;
                    listener.onVoiceStateChanged(active, muted);
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(CoreIpc.ACTION_CORE_STATE_CHANGED);
        filter.addAction(CoreIpc.ACTION_NATIVE_AGENT_STATE);
        filter.addAction(CoreIpc.ACTION_ACTIVE_AGENTS_CHANGED);
        filter.addAction(CoreIpc.ACTION_NETWORK_RECOVERED);
        filter.addAction(CoreIpc.ACTION_OPEN_EXTERNAL_URL);
        filter.addAction(VoiceForegroundService.ACTION_VOICE_STATE_CHANGED);
        CoreIpc.registerInternalReceiver(context, coreIpcReceiver, filter);
    }

    public void unregister(Context context) {
        BroadcastReceiver receiver = coreIpcReceiver;
        coreIpcReceiver = null;
        if (context != null && receiver != null) {
            try {
                context.unregisterReceiver(receiver);
            } catch (Throwable ignored) {
            }
        }
    }
}

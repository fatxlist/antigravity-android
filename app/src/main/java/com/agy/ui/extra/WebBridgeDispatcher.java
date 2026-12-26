package com.agy.ui.extra;

import android.app.Activity;
import android.content.Intent;
import android.os.Handler;
import android.view.View;
import android.webkit.WebView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import com.agy.util.HostActivityResolver;

/** Queues and dispatches native intents, voice events, extra keys, and viewport updates into the WebView. */
public final class WebBridgeDispatcher {

    public interface WebViewProvider {
        WebView getWebView();
    }

    public interface ActiveCheck {
        boolean isActive();
    }

    private final WebViewProvider webViewProvider;
    private String pendingCascadeId;
    private String pendingLaunchAction;
    private final List<String> pendingSharedPayloads = new ArrayList<>();

    public WebBridgeDispatcher(WebViewProvider webViewProvider) {
        this.webViewProvider = webViewProvider;
    }

    public static String quoteJsString(String value) {
        return JSONObject.quote(value)
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029");
    }

    public void handleNotificationIntent(Intent intent, boolean uiReady) {
        if (intent == null) {
            return;
        }
        String raw = intent.getStringExtra(HostActivityResolver.EXTRA_CASCADE_ID);
        if (raw == null || raw.isEmpty()) {
            return;
        }
        intent.removeExtra(HostActivityResolver.EXTRA_CASCADE_ID);
        String cleanId = HostActivityResolver.sanitizeCascadeId(raw);
        if (cleanId == null) {
            return;
        }
        pendingCascadeId = cleanId;
        if (uiReady) {
            flushPendingCascadeId();
        }
    }

    public void flushPendingCascadeId() {
        if (pendingCascadeId == null || pendingCascadeId.isEmpty()) {
            return;
        }
        WebView wv = webViewProvider != null ? webViewProvider.getWebView() : null;
        if (wv == null) {
            return;
        }
        String target = pendingCascadeId;
        pendingCascadeId = null;
        String js = "(function(id){if(typeof window.__agOpenConversation==='function'){"
                + "window.__agOpenConversation(id);"
                + "}else{window.__AG_PENDING_CASCADE_ID__=id;}})(" + quoteJsString(target) + ");";
        wv.evaluateJavascript(js, null);
    }

    public void handleLaunchActionIntent(Intent intent, boolean uiReady) {
        if (intent == null) {
            return;
        }
        String raw = intent.getStringExtra(HostActivityResolver.EXTRA_LAUNCH_ACTION);
        if (raw == null || raw.isEmpty()) {
            return;
        }
        intent.removeExtra(HostActivityResolver.EXTRA_LAUNCH_ACTION);
        String cleanAction = HostActivityResolver.sanitizeLaunchAction(raw);
        if (cleanAction == null) {
            return;
        }
        pendingLaunchAction = cleanAction;
        if (uiReady) {
            flushPendingLaunchAction();
        }
    }

    public void flushPendingLaunchAction() {
        if (pendingLaunchAction == null || pendingLaunchAction.isEmpty()) {
            return;
        }
        WebView wv = webViewProvider != null ? webViewProvider.getWebView() : null;
        if (wv == null) {
            return;
        }
        String action = pendingLaunchAction;
        pendingLaunchAction = null;
        String js = "(function(act){if(typeof window.__agLaunchAction==='function'){"
                + "window.__agLaunchAction(act);"
                + "}else{window.__AG_PENDING_LAUNCH_ACTION__=act;}})(" + quoteJsString(action) + ");";
        wv.evaluateJavascript(js, null);
    }

    public void handleSharedIntent(Intent intent, String extraKey, boolean uiReady) {
        if (intent == null) {
            return;
        }
        String payloadJson = intent.getStringExtra(extraKey);
        if (payloadJson == null || payloadJson.isEmpty()) {
            return;
        }
        intent.removeExtra(extraKey);
        pendingSharedPayloads.add(payloadJson);
        if (uiReady) {
            flushPendingSharedPayloads();
        }
    }

    public void flushPendingSharedPayloads() {
        if (pendingSharedPayloads.isEmpty()) {
            return;
        }
        WebView wv = webViewProvider != null ? webViewProvider.getWebView() : null;
        if (wv == null) {
            return;
        }
        List<String> batch = new ArrayList<>(pendingSharedPayloads);
        pendingSharedPayloads.clear();
        for (String payloadJson : batch) {
            deliverSharedPayloadToJs(wv, payloadJson);
        }
    }

    public void flushPendingOnSplashDismiss() {
        if (!pendingSharedPayloads.isEmpty()) {
            flushPendingSharedPayloads();
        }
        flushPendingCascadeId();
        flushPendingLaunchAction();
    }

    private void deliverSharedPayloadToJs(WebView webView, String payloadJson) {
        String js = "(function(raw){try{var p=JSON.parse(raw);"
                + "if(typeof window.__agDeliverSharedPayload==='function'){"
                + "window.__agDeliverSharedPayload(p);"
                + "}else{window.__AG_PENDING_SHARED_PAYLOAD__=p;}"
                + "}catch(e){console.error('share payload delivery failed',e);}})("
                + quoteJsString(payloadJson) + ");";
        webView.evaluateJavascript(js, null);
    }

    public void dispatchExtraKey(String key, boolean ctrlActive) {
        WebView wv = webViewProvider != null ? webViewProvider.getWebView() : null;
        if (wv == null) {
            return;
        }
        String js = "window.__agExtraKey && window.__agExtraKey("
                + JSONObject.quote(key) + ", " + (ctrlActive ? "true" : "false") + ");";
        wv.evaluateJavascript(js, null);
    }

    public void evaluateScript(String js) {
        if (js == null || js.isEmpty() || webViewProvider == null) {
            return;
        }
        WebView wv = webViewProvider.getWebView();
        if (wv != null) {
            wv.evaluateJavascript(js, null);
        }
    }

    public void notifyExtraKeysVisibilityChanged(boolean visible) {
        WebView wv = webViewProvider != null ? webViewProvider.getWebView() : null;
        if (wv == null) {
            return;
        }
        wv.evaluateJavascript(
                "window.__agExtraKeysVisibilityChanged && window.__agExtraKeysVisibilityChanged("
                        + (visible ? "true" : "false") + ");", null);
    }

    public void deliverVoiceText(String text, boolean isFinal) {
        WebView wv = webViewProvider != null ? webViewProvider.getWebView() : null;
        if (wv == null || text == null) {
            return;
        }
        String js = "window.__agDeliverVoiceText && window.__agDeliverVoiceText("
                + quoteJsString(text) + ", " + (isFinal ? "true" : "false") + ");";
        wv.evaluateJavascript(js, null);
    }

    public void notifyVoiceDictationStateChanged(boolean listening, String error) {
        WebView wv = webViewProvider != null ? webViewProvider.getWebView() : null;
        if (wv == null) {
            return;
        }
        String errArg = error != null ? JSONObject.quote(error) : "null";
        String js = "window.__agVoiceDictationStateChanged && window.__agVoiceDictationStateChanged({listening:"
                + (listening ? "true" : "false") + ",error:" + errArg + "});";
        wv.evaluateJavascript(js, null);
    }

    public void notifyVoiceServiceStateChanged(Activity activity, final boolean active, final boolean muted) {
        if (activity == null) {
            return;
        }
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                WebView wv = webViewProvider != null ? webViewProvider.getWebView() : null;
                if (wv == null) {
                    return;
                }
                String js = "window.__agVoiceServiceStateChanged && window.__agVoiceServiceStateChanged({active:"
                        + (active ? "true" : "false") + ",muted:" + (muted ? "true" : "false") + "});";
                wv.evaluateJavascript(js, null);
            }
        });
    }

    public void setImeAnimating(boolean active, boolean uiReady) {
        if (!uiReady || webViewProvider == null) {
            return;
        }
        WebView wv = webViewProvider.getWebView();
        if (wv == null) {
            return;
        }
        wv.evaluateJavascript("window.__agSetImeAnimating&&window.__agSetImeAnimating("
                + (active ? "true" : "false") + ");", null);
    }

    private static String buildViewportSyncJs(View rootLayout, WebView wv) {
        String dpPrefix = "";
        View src = (rootLayout != null && rootLayout.getWidth() > 0 && rootLayout.getHeight() > 0)
                ? rootLayout : wv;
        if (src != null && src.getResources() != null) {
            float density = src.getResources().getDisplayMetrics().density;
            if (density <= 0f) {
                density = 1f;
            }
            int wDp = Math.round(src.getWidth() / density);
            int hDp = Math.round(src.getHeight() / density);
            if (wDp > 0 && hDp > 0) {
                dpPrefix = "window.__AG_VIEWPORT_DP__={w:" + wDp + ",h:" + hDp + "};";
            }
        }
        return "(function(){try{"
                + dpPrefix
                + "if(window.scrollX||window.scrollY)window.scrollTo(0,0);"
                + "var vv=window.visualViewport,de=document.documentElement;"
                + "if(de){"
                + "var h=(vv&&vv.height)?vv.height:window.innerHeight;"
                + "var w=(vv&&vv.width)?vv.width:window.innerWidth;"
                + "if(h>0)de.style.setProperty('--agy-vvh',Math.round(h)+'px');"
                + "if(w>0)de.style.setProperty('--agy-vvw',Math.round(w)+'px');"
                + "}"
                + "window.dispatchEvent(new Event('resize'));"
                + "if(vv&&typeof vv.dispatchEvent==='function')vv.dispatchEvent(new Event('resize'));"
                + "window.dispatchEvent(new CustomEvent('agy:fold-layout'));"
                + "}catch(e){}})();";
    }

    public void syncFoldableViewport(final View rootLayout, Handler handler, final ActiveCheck activeCheck) {
        if (rootLayout != null) {
            rootLayout.requestLayout();
        }
        final WebView wv = webViewProvider != null ? webViewProvider.getWebView() : null;
        if (wv == null) {
            return;
        }
        wv.requestLayout();
        wv.evaluateJavascript(buildViewportSyncJs(rootLayout, wv), null);
        if (handler != null) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (activeCheck != null && activeCheck.isActive()
                            && webViewProvider != null && webViewProvider.getWebView() == wv) {
                        wv.requestLayout();
                        wv.evaluateJavascript(buildViewportSyncJs(rootLayout, wv), null);
                    }
                }
            }, 140L);
        }
    }

    public static void dispatchNativeAgentState(WebView wv, String conversationId, boolean finished) {
        if (wv == null || conversationId == null || conversationId.isEmpty()) {
            return;
        }
        int status = finished ? 1 : 2;
        String js = "window.__AGY_VERIFIED_AGENT_OBSERVE__&&window.__AGY_VERIFIED_AGENT_OBSERVE__({"
                + "conversationId:" + JSONObject.quote(conversationId)
                + ",status:" + status
                + ",fullyIdle:" + (finished ? "true" : "false")
                + "});";
        wv.evaluateJavascript(js, null);
    }
}

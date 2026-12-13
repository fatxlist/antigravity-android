package com.agy.gateway;

import android.content.Context;
import com.agy.BuildConfig;
import com.agy.core.ApprovalActionReceiver;
import com.agy.core.CoreRuntimeState;
import com.agy.core.DaemonAlarmReceiver;
import com.agy.core.VoiceForegroundService;
import com.agy.gateway.handlers.*;
import com.agy.log.CrashRecorder;
import com.agy.log.LogRingBuffer;
import org.json.JSONObject;

/**
 * Dispatches incoming JSON commands from the environment layer to specialized handlers.
 */
public final class GatewayDispatcher {

    private final Context appContext;
    private volatile NotificationHandler notificationHandler;
    private volatile BrowserHandler browserHandler;
    private volatile WebBrowserAutomationHandler webBrowserAutomationHandler;
    private volatile PowerHandler powerHandler;
    private volatile ClipboardHandler clipboardHandler;
    private volatile DeviceHandler deviceHandler;
    private volatile DoctorHandler doctorHandler;
    private volatile PhoneAgentHandler phoneAgentHandler;
    private volatile PersonalAssistantHandler personalAssistantHandler;
    private final LogRingBuffer logBuffer;
    private final com.agy.log.CommandHistory commandHistory;
    private final ExecHandler execHandler;

    public GatewayDispatcher(Context context, LogRingBuffer logBuffer) {
        this.appContext = context.getApplicationContext();
        this.logBuffer = logBuffer;
        this.commandHistory = new com.agy.log.CommandHistory();
        this.execHandler = new ExecHandler(context, this.commandHistory, logBuffer);
    }

    private NotificationHandler getNotificationHandler() {
        NotificationHandler h = notificationHandler;
        if (h == null) {
            synchronized (this) {
                h = notificationHandler;
                if (h == null) {
                    h = new NotificationHandler(appContext);
                    notificationHandler = h;
                }
            }
        }
        return h;
    }

    private BrowserHandler getBrowserHandler() {
        BrowserHandler h = browserHandler;
        if (h == null) {
            synchronized (this) {
                h = browserHandler;
                if (h == null) {
                    h = new BrowserHandler(appContext);
                    browserHandler = h;
                }
            }
        }
        return h;
    }

    private WebBrowserAutomationHandler getWebBrowserAutomationHandler() {
        WebBrowserAutomationHandler h = webBrowserAutomationHandler;
        if (h == null) {
            synchronized (this) {
                h = webBrowserAutomationHandler;
                if (h == null) {
                    h = new WebBrowserAutomationHandler(appContext);
                    webBrowserAutomationHandler = h;
                }
            }
        }
        return h;
    }

    private PowerHandler getPowerHandler() {
        PowerHandler h = powerHandler;
        if (h == null) {
            synchronized (this) {
                h = powerHandler;
                if (h == null) {
                    h = new PowerHandler(appContext);
                    powerHandler = h;
                }
            }
        }
        return h;
    }

    private ClipboardHandler getClipboardHandler() {
        ClipboardHandler h = clipboardHandler;
        if (h == null) {
            synchronized (this) {
                h = clipboardHandler;
                if (h == null) {
                    h = new ClipboardHandler(appContext);
                    clipboardHandler = h;
                }
            }
        }
        return h;
    }

    private DeviceHandler getDeviceHandler() {
        DeviceHandler h = deviceHandler;
        if (h == null) {
            synchronized (this) {
                h = deviceHandler;
                if (h == null) {
                    h = new DeviceHandler(appContext);
                    deviceHandler = h;
                }
            }
        }
        return h;
    }

    private DoctorHandler getDoctorHandler() {
        DoctorHandler h = doctorHandler;
        if (h == null) {
            synchronized (this) {
                h = doctorHandler;
                if (h == null) {
                    h = new DoctorHandler(appContext);
                    doctorHandler = h;
                }
            }
        }
        return h;
    }

    private PhoneAgentHandler getPhoneAgentHandler() {
        PhoneAgentHandler h = phoneAgentHandler;
        if (h == null) {
            synchronized (this) {
                h = phoneAgentHandler;
                if (h == null) {
                    h = new PhoneAgentHandler(appContext);
                    phoneAgentHandler = h;
                }
            }
        }
        return h;
    }

    private PersonalAssistantHandler getPersonalAssistantHandler() {
        PersonalAssistantHandler h = personalAssistantHandler;
        if (h == null) {
            synchronized (this) {
                h = personalAssistantHandler;
                if (h == null) {
                    h = new PersonalAssistantHandler(appContext);
                    personalAssistantHandler = h;
                }
            }
        }
        return h;
    }

    public JSONObject dispatch(String command, JSONObject payload) {
        if (payload == null) {
            payload = new JSONObject();
        }

        switch (command) {
            case "notify":
                return getNotificationHandler().handle(payload);
            case "subagent_notify":
                return getNotificationHandler().handleSubagent(payload);
            case "approval_poll":
                return ApprovalActionReceiver.handlePoll(appContext, payload);
            case "voice_service":
                return VoiceForegroundService.handleCommand(appContext, payload);
            case "open_url":
                return getBrowserHandler().handle(payload);
            case "browser_auto":
                return getWebBrowserAutomationHandler().handle(payload);
            case "wakelock":
                return getPowerHandler().handle(payload);
            case "clipboard":
            case "clipboard_set":
                return getClipboardHandler().handle(payload);
            case "system_info":
                return getDeviceHandler().handleSystemInfo();
            case "vibrate":
                return getDeviceHandler().handleVibrate(payload);
            case "toast":
                return getDeviceHandler().handleToast(payload);
            case "torch":
                return getDeviceHandler().handleTorch(payload);
            case "ui_status":
                return getPhoneAgentHandler().handleStatus(payload);
            case "ui_tree":
                return getPhoneAgentHandler().handleUiTree(payload);
            case "ui_action":
                return getPhoneAgentHandler().handleUiAction(payload);
            case "ui_screenshot":
                return getPhoneAgentHandler().handleUiScreenshot(payload);
            case "notifications_list":
                return getPhoneAgentHandler().handleNotificationsList(payload);
            case "notification_action":
                return getPhoneAgentHandler().handleNotificationAction(payload);
            case "apps_list":
                return getPhoneAgentHandler().handleAppsList(payload);
            case "app_launch":
                return getPhoneAgentHandler().handleAppLaunch(payload);
            case "send_intent":
                return getPhoneAgentHandler().handleSendIntent(payload);
            case "open_settings":
                return getPhoneAgentHandler().handleOpenSettings(payload);
            case "notification_history":
                try {
                    payload.put("history", true);
                } catch (Exception ignored) {}
                return getPhoneAgentHandler().handleNotificationsList(payload);
            case "vip_rules":
                try {
                    payload.put("action", "vip_rules");
                } catch (Exception ignored) {}
                return getPhoneAgentHandler().handleNotificationAction(payload);
            case "contacts":
                return getPersonalAssistantHandler().handleContacts(payload);
            case "device_calendar":
                return getPersonalAssistantHandler().handleCalendar(payload);
            case "alarms":
                return getPersonalAssistantHandler().handleAlarms(payload);
            case "location":
                return getPersonalAssistantHandler().handleLocation(payload);
            case "comms_history":
                return getPersonalAssistantHandler().handleCommsHistory(payload);
            case "assistant_permissions":
                return getPersonalAssistantHandler().handlePermissions(payload);
            case "logs":
                JSONObject logsResp = new JSONObject();
                try {
                    int tail = payload.optInt("tail", 50);
                    logsResp.put("ok", true);
                    logsResp.put("logs", LogRingBuffer.toJsonArray(logBuffer.getRecent(tail)));
                } catch (Exception ignored) {}
                return logsResp;
            case "exec":
                return execHandler.handle(payload);
            case "exec_start":
                return execHandler.start(payload);
            case "exec_status":
            case "exec_poll":
                return execHandler.status(payload);
            case "exec_cancel":
                return execHandler.cancel(payload);
            case "exec_list":
            case "tasks":
                return execHandler.list(payload);
            case "commands":
                JSONObject cmdResp = new JSONObject();
                try {
                    int limit = payload.optInt("limit", 20);
                    cmdResp.put("ok", true);
                    cmdResp.put("commands", com.agy.log.CommandHistory.toJsonArray(commandHistory.getRecent(limit)));
                } catch (Exception ignored) {}
                return cmdResp;
            case "command_get":
                JSONObject singleResp = new JSONObject();
                try {
                    String id = payload.optString("id", "");
                    com.agy.log.CommandRecord rec = commandHistory.getById(id);
                    singleResp.put("ok", rec != null);
                    singleResp.put("command", rec != null ? rec.toJson() : JSONObject.NULL);
                } catch (Exception ignored) {}
                return singleResp;
            case "crash":
                JSONObject crashResp = new JSONObject();
                try {
                    JSONObject latest = CrashRecorder.getLatestCrash();
                    crashResp.put("ok", true);
                    crashResp.put("crash", latest != null ? latest : JSONObject.NULL);
                } catch (Exception ignored) {}
                return crashResp;
            case "daemon_alarm_sync":
                JSONObject alarmResp = new JSONObject();
                try {
                    long triggerAtMs = payload != null ? payload.optLong("trigger_at_ms", 0L) : 0L;
                    boolean okAlarm = DaemonAlarmReceiver.scheduleWakeup(appContext, triggerAtMs);
                    alarmResp.put("ok", okAlarm);
                    alarmResp.put("trigger_at_ms", Math.max(0L, triggerAtMs));
                } catch (Exception e) {
                    try {
                        alarmResp.put("ok", false);
                        alarmResp.put("error", e.getMessage());
                    } catch (Exception ignored) {}
                }
                return alarmResp;
            case "daemon_boot_autostart":
                JSONObject bootResp = new JSONObject();
                try {
                    if (payload != null && payload.has("enabled")) {
                        DaemonAlarmReceiver.setBootAutostartEnabled(
                                appContext, payload.optBoolean("enabled", false));
                    }
                    bootResp.put("ok", true);
                    bootResp.put("enabled", DaemonAlarmReceiver.isBootAutostartEnabled(appContext));
                } catch (Exception e) {
                    try {
                        bootResp.put("ok", false);
                        bootResp.put("error", e.getMessage());
                    } catch (Exception ignored) {}
                }
                return bootResp;
            case "status":
            case "health":
                JSONObject st = new JSONObject();
                try {
                    st.put("ok", true);
                    st.put("status", "online");
                    try { st.put("app_version", BuildConfig.APP_VERSION_NAME); } catch (Throwable ignored) {}
                    boolean ready = CoreRuntimeState.serverUrl != null && !CoreRuntimeState.serverUrl.trim().isEmpty();
                    JSONObject core = new JSONObject();
                    core.put("ready", ready);
                    core.put("restarting", CoreRuntimeState.restarting);
                    core.put("last_error", CoreRuntimeState.lastError == null ? JSONObject.NULL : CoreRuntimeState.lastError);
                    core.put("ready_generation", CoreRuntimeState.readyGeneration);
                    st.put("core", core);
                } catch (Exception ignored) {}
                return st;
            case "doctor":
                return getDoctorHandler().doctor();
            case "repair":
                return getDoctorHandler().repair(payload);
            default:
                JSONObject err = new JSONObject();
                try {
                    err.put("ok", false);
                    err.put("error", "unknown command: " + command);
                } catch (Exception ignored) {}
                return err;
        }
    }

    public com.agy.log.CommandHistory getCommandHistory() {
        return commandHistory;
    }

    public boolean hasActiveWork() {
        PowerHandler ph = powerHandler;
        WebBrowserAutomationHandler wb = webBrowserAutomationHandler;
        return execHandler.hasRunningTasks()
                || (ph != null && ph.hasActiveLocks())
                || (wb != null && wb.isBusy());
    }

    public void trimMemory(boolean critical) {
        WebBrowserAutomationHandler wb = webBrowserAutomationHandler;
        if (critical && wb != null && !wb.isBusy()) {
            wb.close();
        }
    }

    public void releaseResources() {
        execHandler.shutdown();
        WebBrowserAutomationHandler wb = webBrowserAutomationHandler;
        if (wb != null) {
            wb.close();
        }
        PowerHandler ph = powerHandler;
        if (ph != null) {
            ph.releaseAll();
        }
        if (VoiceForegroundService.isActive()) {
            VoiceForegroundService.stop(appContext);
        }
    }
}

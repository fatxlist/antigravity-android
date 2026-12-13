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
    private final NotificationHandler notificationHandler;
    private final BrowserHandler browserHandler;
    private final WebBrowserAutomationHandler webBrowserAutomationHandler;
    private final PowerHandler powerHandler;
    private final ClipboardHandler clipboardHandler;
    private final DeviceHandler deviceHandler;
    private final DoctorHandler doctorHandler;
    private final PhoneAgentHandler phoneAgentHandler;
    private final PersonalAssistantHandler personalAssistantHandler;
    private final LogRingBuffer logBuffer;
    private final com.agy.log.CommandHistory commandHistory;
    private final ExecHandler execHandler;

    public GatewayDispatcher(Context context, LogRingBuffer logBuffer) {
        this.appContext = context.getApplicationContext();
        this.notificationHandler = new NotificationHandler(context);
        this.browserHandler = new BrowserHandler(context);
        this.webBrowserAutomationHandler = new WebBrowserAutomationHandler(context);
        this.powerHandler = new PowerHandler(context);
        this.clipboardHandler = new ClipboardHandler(context);
        this.deviceHandler = new DeviceHandler(context);
        this.doctorHandler = new DoctorHandler(context);
        this.phoneAgentHandler = new PhoneAgentHandler(context);
        this.personalAssistantHandler = new PersonalAssistantHandler(context);
        this.logBuffer = logBuffer;
        this.commandHistory = new com.agy.log.CommandHistory();
        this.execHandler = new ExecHandler(context, this.commandHistory, logBuffer);
    }

    public JSONObject dispatch(String command, JSONObject payload) {
        if (payload == null) {
            payload = new JSONObject();
        }

        switch (command) {
            case "notify":
                return notificationHandler.handle(payload);
            case "subagent_notify":
                return notificationHandler.handleSubagent(payload);
            case "approval_poll":
                return ApprovalActionReceiver.handlePoll(appContext, payload);
            case "voice_service":
                return VoiceForegroundService.handleCommand(appContext, payload);
            case "open_url":
                return browserHandler.handle(payload);
            case "browser_auto":
                return webBrowserAutomationHandler.handle(payload);
            case "wakelock":
                return powerHandler.handle(payload);
            case "clipboard":
            case "clipboard_set":
                return clipboardHandler.handle(payload);
            case "system_info":
                return deviceHandler.handleSystemInfo();
            case "vibrate":
                return deviceHandler.handleVibrate(payload);
            case "toast":
                return deviceHandler.handleToast(payload);
            case "torch":
                return deviceHandler.handleTorch(payload);
            case "ui_status":
                return phoneAgentHandler.handleStatus(payload);
            case "ui_tree":
                return phoneAgentHandler.handleUiTree(payload);
            case "ui_action":
                return phoneAgentHandler.handleUiAction(payload);
            case "ui_screenshot":
                return phoneAgentHandler.handleUiScreenshot(payload);
            case "notifications_list":
                return phoneAgentHandler.handleNotificationsList(payload);
            case "notification_action":
                return phoneAgentHandler.handleNotificationAction(payload);
            case "apps_list":
                return phoneAgentHandler.handleAppsList(payload);
            case "app_launch":
                return phoneAgentHandler.handleAppLaunch(payload);
            case "send_intent":
                return phoneAgentHandler.handleSendIntent(payload);
            case "open_settings":
                return phoneAgentHandler.handleOpenSettings(payload);
            case "notification_history":
                try {
                    payload.put("history", true);
                } catch (Exception ignored) {}
                return phoneAgentHandler.handleNotificationsList(payload);
            case "vip_rules":
                try {
                    payload.put("action", "vip_rules");
                } catch (Exception ignored) {}
                return phoneAgentHandler.handleNotificationAction(payload);
            case "contacts":
                return personalAssistantHandler.handleContacts(payload);
            case "device_calendar":
                return personalAssistantHandler.handleCalendar(payload);
            case "alarms":
                return personalAssistantHandler.handleAlarms(payload);
            case "location":
                return personalAssistantHandler.handleLocation(payload);
            case "comms_history":
                return personalAssistantHandler.handleCommsHistory(payload);
            case "assistant_permissions":
                return personalAssistantHandler.handlePermissions(payload);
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
                return doctorHandler.doctor();
            case "repair":
                return doctorHandler.repair(payload);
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
        return execHandler.hasRunningTasks()
                || powerHandler.hasActiveLocks()
                || webBrowserAutomationHandler.isBusy();
    }

    public void releaseResources() {
        execHandler.shutdown();
        webBrowserAutomationHandler.close();
        powerHandler.releaseAll();
        if (VoiceForegroundService.isActive()) {
            VoiceForegroundService.stop(appContext);
        }
    }
}

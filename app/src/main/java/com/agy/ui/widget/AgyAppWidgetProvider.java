package com.agy.ui.widget;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.widget.RemoteViews;

import com.agy.R;
import com.agy.core.CoreRuntimeState;
import com.agy.util.HostActivityResolver;

/**
 * Compact home-screen widget exposing New Chat, Voice Dictation, and core readiness.
 */
public final class AgyAppWidgetProvider extends AppWidgetProvider {

    @Override
    public void onUpdate(Context context, AppWidgetManager appWidgetManager, int[] appWidgetIds) {
        if (context == null || appWidgetManager == null || appWidgetIds == null) {
            return;
        }
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        Intent openIntent = HostActivityResolver.createOpenIntent(context);
        Intent newIntent = HostActivityResolver.createLaunchActionIntent(context, HostActivityResolver.ACTION_NEW_RUN);
        Intent voiceIntent = HostActivityResolver.createLaunchActionIntent(context, HostActivityResolver.ACTION_VOICE_RUN);

        PendingIntent openPi = PendingIntent.getActivity(context, 4100, openIntent, piFlags);
        PendingIntent newPi = PendingIntent.getActivity(context, 4101, newIntent, piFlags);
        PendingIntent voicePi = PendingIntent.getActivity(context, 4102, voiceIntent, piFlags);

        String label = CoreRuntimeState.serviceActive ? "Antigravity · Live" : "Antigravity";
        for (int id : appWidgetIds) {
            RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_agy);
            views.setTextViewText(R.id.widget_status, label);
            views.setOnClickPendingIntent(R.id.widget_status, openPi);
            views.setOnClickPendingIntent(R.id.widget_new_chat, newPi);
            views.setOnClickPendingIntent(R.id.widget_voice, voicePi);
            appWidgetManager.updateAppWidget(id, views);
        }
    }
}

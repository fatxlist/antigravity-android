package com.agy.oauth;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Receives {@link QuotaResetNotifier#ACTION_QUOTA_RESET_CHECK} alarms and posts quota-reset alerts. */
public final class QuotaResetAlarmReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        if (!QuotaResetNotifier.ACTION_QUOTA_RESET_CHECK.equals(intent.getAction())) {
            return;
        }
        QuotaResetNotifier.checkAndNotify(context);
    }
}

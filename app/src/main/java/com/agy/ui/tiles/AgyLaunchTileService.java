package com.agy.ui.tiles;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.util.Log;

import com.agy.util.HostActivityResolver;

import java.lang.reflect.Method;

/**
 * Base Quick Settings tile that unlocks the device if needed and opens the active
 * launcher Activity with a validated launch action extra.
 */
abstract class AgyLaunchTileService extends TileService {

    private static final String TAG = "AgyLaunchTile";

    protected abstract String getLaunchAction();

    protected abstract int getRequestCode();

    @Override
    public void onStartListening() {
        super.onStartListening();
        Tile tile = getQsTile();
        if (tile != null) {
            tile.setState(Tile.STATE_INACTIVE);
            tile.updateTile();
        }
    }

    @Override
    public void onClick() {
        super.onClick();
        unlockAndRun(new Runnable() {
            @Override
            public void run() {
                openWithAction();
            }
        });
    }

    private void openWithAction() {
        Intent launch = HostActivityResolver.createLaunchActionIntent(this, getLaunchAction());
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                PendingIntent pi = PendingIntent.getActivity(
                        this,
                        getRequestCode(),
                        launch,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                Method m = TileService.class.getMethod("startActivityAndCollapse", PendingIntent.class);
                m.invoke(this, pi);
                return;
            } catch (Exception e) {
                Log.w(TAG, "PendingIntent startActivityAndCollapse failed, falling back to Intent", e);
            }
        }
        try {
            startActivityAndCollapse(launch);
        } catch (Exception e) {
            Log.e(TAG, "failed launching tile action " + getLaunchAction(), e);
        }
    }
}

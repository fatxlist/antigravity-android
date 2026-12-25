package com.agy.ui.tiles;

import com.agy.util.HostActivityResolver;

/** Quick Settings tile that starts a new chat in Antigravity. */
public final class NewRunTileService extends AgyLaunchTileService {

    @Override
    protected String getLaunchAction() {
        return HostActivityResolver.ACTION_NEW_RUN;
    }

    @Override
    protected int getRequestCode() {
        return 3101;
    }
}

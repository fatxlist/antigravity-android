package com.agy.ui.tiles;

import com.agy.util.HostActivityResolver;

/** Quick Settings tile that starts a new chat with voice dictation in Antigravity. */
public final class VoiceRunTileService extends AgyLaunchTileService {

    @Override
    protected String getLaunchAction() {
        return HostActivityResolver.ACTION_VOICE_RUN;
    }

    @Override
    protected int getRequestCode() {
        return 3102;
    }
}

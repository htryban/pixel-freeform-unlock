package com.trydent.pixelfreeform;

import android.content.Intent;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

abstract class ArrangeTileService extends TileService {
    abstract String action();

    @Override
    public void onStartListening() {
        Tile tile = getQsTile();
        if (tile != null) {
            tile.setState(Tile.STATE_INACTIVE);
            tile.updateTile();
        }
    }

    @Override
    public void onClick() {
        final Intent intent = new Intent(action()).setPackage(Shared.SYSTEMUI);
        Runnable send = new Runnable() {
            @Override
            public void run() {
                sendBroadcast(intent);
            }
        };
        if (isLocked()) {
            unlockAndRun(send);
        } else {
            send.run();
        }
    }
}

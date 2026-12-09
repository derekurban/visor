package local.visor.videoswitch;

import android.app.PendingIntent;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

public class ProfileTile extends TileService {
    @Override public void onStartListening() {
        super.onStartListening();
        refresh();
    }

    @Override public void onClick() {
        super.onClick();
        SharedPreferences prefs = SwitchActivity.preferences(this);
        if (prefs.getBoolean("enabled", false)) {
            try {
                startForegroundService(SwitchService.switchIntent(this));
                return;
            } catch (IllegalStateException | SecurityException ignored) {
                // A stopped service may need to be started from its activity.
            }
        }
        Intent settings = new Intent(this, SwitchActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, settings, PendingIntent.FLAG_IMMUTABLE));
        } else {
            startActivityAndCollapse(settings);
        }
    }

    private void refresh() {
        Tile tile = getQsTile();
        if (tile == null) return;
        SharedPreferences prefs = SwitchActivity.preferences(this);
        boolean enabled = prefs.getBoolean("enabled", false);
        String profile = prefs.getString("profile", "");
        tile.setLabel("Video Profile");
        tile.setSubtitle(!enabled ? "Tap to set up" : switch (profile) {
            case "1" -> "3K/30";
            case "0" -> "1080p/30 Auto";
            default -> "Waiting for glasses";
        });
        tile.setState(enabled && profile.equals("1") ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.updateTile();
    }
}

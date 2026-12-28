package com.z7x.netflixcompanion;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.util.Log;

public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "Z7xBoot";
    public static final String ACTION_IMPORT_CONFIG = "com.z7x.netflixcompanion.ACTION_IMPORT_CONFIG";
    public static final String ACTION_XGIMI_STR_ON = "xgimi.intent.action.STR_ON";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        Log.i(TAG, "Received broadcast: " + action);

        boolean imported = VpnConfigManager.importFromTempIfPresent(context);
        if (!VpnConfigManager.hasMihomoConfig(context)) {
            return;
        }

        if (VpnService.prepare(context) == null) {
            Intent svc = new Intent(context, Z7xVpnService.class);
            if (imported || ACTION_IMPORT_CONFIG.equals(action)) {
                svc.setAction(Z7xVpnService.ACTION_RELOAD);
            } else if (ACTION_XGIMI_STR_ON.equals(action)) {
                svc.setAction(Z7xVpnService.ACTION_STR_WAKE);
            } else {
                svc.setAction(Z7xVpnService.ACTION_START);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
        }
    }
}

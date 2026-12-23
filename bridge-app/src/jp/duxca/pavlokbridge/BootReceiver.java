package jp.duxca.pavlokbridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Best-effort restart after reboot; platform FGS restrictions may block it. */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        try {
            BridgeService.start(context);
        } catch (Exception e) {
            Log.w("PavlokBridge/Boot", "FGS start after boot blocked: " + e);
        }
    }
}

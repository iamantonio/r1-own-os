package com.av.r1.home;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Brings Edison back after the launcher replaces itself (OTA or adb install -r).
 *
 * The install force-stops this app, and Android then shows whatever task was behind
 * it, often Android Settings (the side-button double press opens it). With no nav
 * bar and nothing listening to the side button, the owner was stuck there.
 */
public final class UpdatedReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (!Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) return;
        try {
            Intent home = new Intent(ctx, HomeActivity.class)
                    .setAction(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            ctx.startActivity(home);
            Log.i("R1Update", "launcher updated; reopened Edison");
        } catch (Exception e) {
            Log.w("R1Update", "could not reopen Edison after update: " + e);
        }
    }
}

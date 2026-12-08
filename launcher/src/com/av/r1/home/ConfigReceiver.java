package com.av.r1.home;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Provisioning hook for the gateway URL and device token, for adb and root
 * scripts only. The manifest protects it with WRITE_SECURE_SETTINGS, which
 * the shell, root and system hold and no third-party app can get:
 *
 *   adb shell am broadcast -n com.av.r1.home/.ConfigReceiver \
 *       -a com.av.r1.home.ACTION_CONFIG --es gateway_url wss://host --es token TOKEN
 */
public class ConfigReceiver extends BroadcastReceiver {
    public static final String ACTION_CONFIG = "com.av.r1.home.ACTION_CONFIG";
    /** Sent to HomeActivity after a change; carries no config itself. */
    public static final String EXTRA_CONFIG_CHANGED = "r1_config_changed";

    @Override public void onReceive(Context ctx, Intent intent) {
        if (intent == null || !ACTION_CONFIG.equals(intent.getAction())) return;
        String url = intent.getStringExtra("gateway_url");
        String tok = intent.getStringExtra("token");
        if (url == null && tok == null) return;
        new ConfigStore(ctx).save(url, tok);
        Intent home = new Intent(ctx, HomeActivity.class)
                .setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .putExtra(EXTRA_CONFIG_CHANGED, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try { ctx.startActivity(home); } catch (Exception ignored) { }
    }
}

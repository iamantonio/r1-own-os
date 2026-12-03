package com.av.r1.home;

import android.content.Context;
import android.content.SharedPreferences;

public final class ConfigStore {
    public static final int APP_VERSION_CODE = 14;
    public static final String APP_VERSION_NAME = "0.10.0";

    private static final String PREFS = "r1_ai_config";
    private static final String KEY_GATEWAY_URL = "gateway_url";
    private static final String KEY_DEVICE_TOKEN = "device_token";
    private static final String KEY_DOCK_MODE = "dock_mode";
    private static final String KEY_BRIGHTNESS = "brightness";
    private static final String KEY_INTERP_LANG = "interp_lang";

    // Defaults work out-of-the-box for LAN testing; override via Settings or ACTION_CONFIG for Tailscale VPS.
    private static final String DEFAULT_GATEWAY_URL = "http://192.168.0.179:8787";
    private static final String DEFAULT_DEVICE_TOKEN = "r1-dev-device-token-change-me";

    private final SharedPreferences prefs;

    public ConfigStore(Context ctx) {
        this.prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public String getGatewayHttpUrl() {
        String u = prefs.getString(KEY_GATEWAY_URL, DEFAULT_GATEWAY_URL);
        if (u == null || u.trim().isEmpty()) return DEFAULT_GATEWAY_URL;
        u = u.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    public String getGatewayWsUrl() {
        String http = getGatewayHttpUrl();
        if (http.startsWith("https://")) return "wss://" + http.substring(8) + "/ws/device";
        if (http.startsWith("http://")) return "ws://" + http.substring(7) + "/ws/device";
        if (http.startsWith("ws://") || http.startsWith("wss://")) return http + "/ws/device";
        return "ws://" + http + "/ws/device";
    }

    public String getDeviceToken() {
        String t = prefs.getString(KEY_DEVICE_TOKEN, DEFAULT_DEVICE_TOKEN);
        return (t == null || t.trim().isEmpty()) ? DEFAULT_DEVICE_TOKEN : t.trim();
    }

    public void save(String gatewayUrl, String token) {
        SharedPreferences.Editor ed = prefs.edit();
        if (gatewayUrl != null && !gatewayUrl.trim().isEmpty()) {
            ed.putString(KEY_GATEWAY_URL, gatewayUrl.trim());
        }
        if (token != null && !token.trim().isEmpty()) {
            ed.putString(KEY_DEVICE_TOKEN, token.trim());
        }
        ed.apply();
    }

    public boolean isDockModeEnabled() {
        return prefs.getBoolean(KEY_DOCK_MODE, true);
    }

    public void setDockModeEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_DOCK_MODE, enabled).apply();
    }

    public float getBrightness() {
        return prefs.getFloat(KEY_BRIGHTNESS, -1f); // -1 = system default
    }

    public void setBrightness(float b) {
        prefs.edit().putFloat(KEY_BRIGHTNESS, b).apply();
    }

    public String getInterpLang() {
        return prefs.getString(KEY_INTERP_LANG, "Spanish");
    }

    public void setInterpLang(String lang) {
        if (lang != null && !lang.trim().isEmpty()) {
            prefs.edit().putString(KEY_INTERP_LANG, lang.trim()).apply();
        }
    }
}

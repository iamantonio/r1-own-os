package com.av.r1.home;

import android.content.Context;
import android.content.SharedPreferences;

public final class ConfigStore {
    public static final int APP_VERSION_CODE = BuildConfig.VERSION_CODE;
    public static final String APP_VERSION_NAME = BuildConfig.VERSION_NAME;

    private static final String PREFS = "r1_ai_config";
    private static final String KEY_GATEWAY_URL = "gateway_url";
    private static final String KEY_DEVICE_TOKEN = "device_token";
    private static final String KEY_DOCK_MODE = "dock_mode";
    private static final String KEY_BRIGHTNESS = "brightness";
    private static final String KEY_INTERP_LANG = "interp_lang";
    private static final String KEY_AVATAR_SOURCE = "avatar_source";
    private static final String KEY_UI_THEME = "ui_theme";
    private static final String KEY_EDISON_OUTFIT = "edison_outfit";
    private static final String KEY_WAKE_WORD = "wake_word_enabled";
    private static final String KEY_LAST_MORNING_BRIEF_DATE = "last_morning_brief_date";
    private static final String KEY_JARVIS_OS_MIGRATED_V1 = "jarvis_os_migrated_v1";

    // Placeholder default; configure via Companion Web UI QR (r1cfg://), Settings, or ConfigReceiver (adb).
    private static final String DEFAULT_GATEWAY_URL = "http://127.0.0.1:8787";
    private static final String DEFAULT_DEVICE_TOKEN = "r1-dev-device-token-change-me";

    private final SharedPreferences prefs;

    public ConfigStore(Context ctx) {
        this.prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        migrateToJarvisOsOnce();
    }

    /**
     * One-time migration for devices upgrading from the legacy plush/amber defaults:
     * switch default avatar & theme to Jarvis Arc Core + Cyan once, while preserving
     * any explicit choice the user makes afterwards.
     */
    private void migrateToJarvisOsOnce() {
        if (prefs.getBoolean(KEY_JARVIS_OS_MIGRATED_V1, false)) return;
        SharedPreferences.Editor ed = prefs.edit().putBoolean(KEY_JARVIS_OS_MIGRATED_V1, true);
        String oldAvatar = prefs.getString(KEY_AVATAR_SOURCE, "");
        if ("plush".equals(oldAvatar) || oldAvatar.isEmpty()) {
            ed.putString(KEY_AVATAR_SOURCE, "jarvis");
        }
        String oldTheme = prefs.getString(KEY_UI_THEME, "");
        if ("amber".equals(oldTheme) || oldTheme.isEmpty()) {
            ed.putString(KEY_UI_THEME, "jarvis_cyan");
        }
        ed.apply();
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
        boolean hasToken = token != null && !token.trim().isEmpty();
        if (gatewayUrl != null && !gatewayUrl.trim().isEmpty()) {
            String next = gatewayUrl.trim();
            // Never carry the current token over to a different host: a new
            // gateway gets a token only if one is supplied with it.
            if (!hasToken && !sameHost(getGatewayHttpUrl(), next)) {
                ed.remove(KEY_DEVICE_TOKEN);
            }
            ed.putString(KEY_GATEWAY_URL, next);
        }
        if (hasToken) {
            ed.putString(KEY_DEVICE_TOKEN, token.trim());
        }
        ed.apply();
    }

    private static boolean sameHost(String a, String b) {
        String ha = hostOf(a), hb = hostOf(b);
        return ha != null && ha.equalsIgnoreCase(hb);
    }

    /** Host of a gateway URL, which may be stored without a scheme ("10.0.0.2:8787"). */
    static String hostOf(String url) {
        if (url == null) return null;
        String u = url.trim();
        if (!u.contains("://")) u = "http://" + u;
        try {
            return android.net.Uri.parse(u).getHost();
        } catch (Exception e) {
            return null;
        }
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

    public String getAvatarSource() {
        return prefs.getString(KEY_AVATAR_SOURCE, "jarvis");
    }

    public void setAvatarSource(String src) {
        if (src != null && !src.isEmpty()) {
            prefs.edit().putString(KEY_AVATAR_SOURCE, src).apply();
        }
    }

    public String getUiTheme() {
        return prefs.getString(KEY_UI_THEME, "jarvis_cyan");
    }

    public void setUiTheme(String theme) {
        if (theme != null && !theme.isEmpty()) {
            prefs.edit().putString(KEY_UI_THEME, theme).apply();
        }
    }

    /** -1 = automatic Daily Outfit rotation based on DAY_OF_YEAR; 0..6 = pinned colorway. */
    public int getEdisonOutfit() {
        return prefs.getInt(KEY_EDISON_OUTFIT, -1);
    }

    public void setEdisonOutfit(int idx) {
        prefs.edit().putInt(KEY_EDISON_OUTFIT, idx).apply();
    }

    /** Opt-in docked "Hey Muse" wake word (default OFF). */
    public boolean isWakeWordEnabled() {
        return prefs.getBoolean(KEY_WAKE_WORD, false);
    }

    public void setWakeWordEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_WAKE_WORD, enabled).apply();
    }

    public String getLastMorningBriefDate() {
        return prefs.getString(KEY_LAST_MORNING_BRIEF_DATE, "");
    }

    public void setLastMorningBriefDate(String yyyyMmDd) {
        prefs.edit().putString(KEY_LAST_MORNING_BRIEF_DATE, yyyyMmDd == null ? "" : yyyyMmDd).apply();
    }
}

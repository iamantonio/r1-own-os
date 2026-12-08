package org.json;

import java.util.LinkedHashMap;
import java.util.Map;

/** Minimal host-JVM test shim for Android's org.json.JSONObject (never packaged into the APK). */
public class JSONObject {
    private final Map<String, Object> map = new LinkedHashMap<>();

    public JSONObject put(String key, Object value) {
        map.put(key, value);
        return this;
    }

    public boolean isNull(String key) {
        return map.get(key) == null;
    }

    public boolean has(String key) {
        return map.containsKey(key);
    }

    public String optString(String key, String fallback) {
        Object v = map.get(key);
        return v == null ? fallback : String.valueOf(v);
    }

    public String optString(String key) {
        return optString(key, "");
    }

    public int optInt(String key, int fallback) {
        Object v = map.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return Integer.parseInt((String) v); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    public int optInt(String key) {
        return optInt(key, 0);
    }

    public long optLong(String key, long fallback) {
        Object v = map.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try { return Long.parseLong((String) v); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    public long optLong(String key) {
        return optLong(key, 0L);
    }

    public boolean optBoolean(String key, boolean fallback) {
        Object v = map.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof String) {
            if ("true".equalsIgnoreCase((String) v)) return true;
            if ("false".equalsIgnoreCase((String) v)) return false;
        }
        return fallback;
    }

    public boolean optBoolean(String key) {
        return optBoolean(key, false);
    }

    public JSONObject optJSONObject(String key) {
        Object v = map.get(key);
        return (v instanceof JSONObject) ? (JSONObject) v : null;
    }

    public JSONArray optJSONArray(String key) {
        Object v = map.get(key);
        return (v instanceof JSONArray) ? (JSONArray) v : null;
    }
}

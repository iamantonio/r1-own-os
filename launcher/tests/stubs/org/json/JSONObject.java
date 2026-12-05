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

    public String optString(String key, String fallback) {
        Object v = map.get(key);
        return v == null ? fallback : String.valueOf(v);
    }

    public String optString(String key) {
        return optString(key, "");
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

package org.json;

import java.util.ArrayList;
import java.util.List;

/** Minimal host-JVM test shim for Android's org.json.JSONArray (never packaged into the APK). */
public class JSONArray {
    private final List<Object> items = new ArrayList<>();

    public JSONArray put(Object value) {
        items.add(value);
        return this;
    }

    public int length() {
        return items.size();
    }

    public JSONObject optJSONObject(int index) {
        if (index < 0 || index >= items.size()) return null;
        Object v = items.get(index);
        return (v instanceof JSONObject) ? (JSONObject) v : null;
    }

    public String optString(int index, String fallback) {
        if (index < 0 || index >= items.size()) return fallback;
        Object v = items.get(index);
        return v == null ? fallback : String.valueOf(v);
    }
}

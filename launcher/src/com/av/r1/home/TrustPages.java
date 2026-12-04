package com.av.r1.home;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Iterator;

/**
 * Text for the History and Privacy pages, built from the gateway's
 * /api/ledger and /api/privacy/today responses. Kept out of HomeActivity so the
 * activity only fetches and shows.
 */
final class TrustPages {
    private TrustPages() { }

    static String historyTitle(JSONObject json) {
        JSONArray entries = json.optJSONArray("entries");
        return "HISTORY · LAST " + (entries != null ? entries.length() : 0);
    }

    static String historyBody(JSONObject json) {
        JSONArray entries = json.optJSONArray("entries");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; entries != null && i < entries.length(); i++) {
            JSONObject e = entries.optJSONObject(i);
            if (e == null) continue;
            String ts = e.optString("ts", "");
            String when = ts.length() >= 16 ? ts.substring(5, 10) + " " + ts.substring(11, 16) : ts;
            String kind = "agent_job".equals(e.optString("kind")) ? "AGENT" : "MUSE";
            sb.append(when).append(" UTC · ").append(kind).append(" · ")
                    .append(e.optString("outcome", "").toUpperCase()).append('\n')
                    .append(e.optString("title", "")).append("\n\n");
        }
        return sb.length() > 0 ? sb.toString().trim() : "Nothing approved or run yet.";
    }

    static String privacyTitle(JSONObject json) {
        return "PRIVACY · " + json.optString("date", "TODAY");
    }

    static String privacyBody(JSONObject json) {
        StringBuilder sb = new StringBuilder("What left this R1 today, and where it went:\n\n");
        JSONObject providers = json.optJSONObject("providers");
        Iterator<String> it = providers != null ? providers.keys() : null;
        boolean any = false;
        while (it != null && it.hasNext()) {
            String name = it.next();
            JSONObject p = providers.optJSONObject(name);
            if (p == null) continue;
            any = true;
            sb.append(name.toUpperCase()).append('\n').append(p.optInt("requests")).append(" requests");
            if (p.optDouble("audio_seconds", 0) > 0) sb.append(" · ").append(p.optDouble("audio_seconds")).append(" s audio");
            if (p.optInt("images") > 0) sb.append(" · ").append(p.optInt("images")).append(" photos");
            if (p.optInt("text_chars") > 0) sb.append(" · ").append(p.optInt("text_chars")).append(" chars");
            JSONArray hosts = p.optJSONArray("hosts");
            if (hosts != null && hosts.length() > 0) {
                sb.append('\n');
                for (int h = 0; h < hosts.length(); h++) sb.append(h > 0 ? ", " : "").append(hosts.optString(h));
            }
            sb.append("\n\n");
        }
        if (!any) sb.append("Nothing yet today.\n\n");
        JSONArray local = json.optJSONArray("stays_local");
        if (local != null && local.length() > 0) {
            sb.append("STAYS ON YOUR OWN MACHINES\n");
            for (int i = 0; i < local.length(); i++) sb.append("· ").append(local.optString(i)).append('\n');
        }
        return sb.toString().trim();
    }
}

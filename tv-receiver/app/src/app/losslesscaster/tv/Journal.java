package app.losslesscaster.tv;

import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What was watched here and how far. A phone that was asleep reads it later and brings its own
 * progress up to date. "track" is the phone's own description of the video and means nothing here.
 */
final class Journal {
    private static final String NAME = "journal";
    private static final int MOST = 30;
    private static final long KEPT_MS = 14L * 24 * 3_600_000;

    private final SharedPreferences prefs;

    Journal(SharedPreferences prefs) {
        this.prefs = prefs;
    }

    private static List<JSONObject> read(SharedPreferences prefs) {
        List<JSONObject> list = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(prefs.getString(NAME, "[]"));
            for (int i = 0; i < a.length(); i++) list.add(a.getJSONObject(i));
        } catch (JSONException e) {
            list.clear();
        }
        return list;
    }

    /** Called on the main thread. */
    void save(String track, long position, long duration, boolean ended) {
        if (track == null || track.isEmpty() || duration <= 0) return;
        long now = System.currentTimeMillis();
        JSONArray a = new JSONArray();
        try {
            List<JSONObject> list = read(prefs);
            for (JSONObject o : list) {
                if (!track.equals(o.optString("track"))) continue;
                // Leaving a finished video must not make it unfinished again.
                ended |= o.optInt("end") == 1 && position > duration - 5000;
            }
            a.put(new JSONObject().put("track", track).put("at", position).put("of", duration)
                    .put("end", ended ? 1 : 0).put("when", now));
            for (JSONObject o : list) {
                if (a.length() < MOST && !track.equals(o.optString("track")) && now - o.optLong("when") < KEPT_MS) a.put(o);
            }
        } catch (JSONException e) {
            return;
        }
        prefs.edit().putString(NAME, a.toString()).apply();
    }

    /** The answer to a phone: numbered rows, the newest first. Ages, because clocks differ. */
    static Map<String, String> answer(SharedPreferences prefs) {
        List<JSONObject> list = read(prefs);
        Map<String, String> m = Wire.map("ok", "1", "rows", Integer.toString(list.size()));
        long now = System.currentTimeMillis();
        for (int i = 0; i < list.size(); i++) {
            JSONObject o = list.get(i);
            m.put("track" + i, o.optString("track"));
            m.put("at" + i, Long.toString(o.optLong("at")));
            m.put("of" + i, Long.toString(o.optLong("of")));
            m.put("end" + i, Integer.toString(o.optInt("end")));
            m.put("age" + i, Long.toString(Math.max(0, now - o.optLong("when"))));
        }
        return m;
    }
}

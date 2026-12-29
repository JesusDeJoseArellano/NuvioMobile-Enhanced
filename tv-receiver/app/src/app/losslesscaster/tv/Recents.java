package app.losslesscaster.tv;

import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** What was streamed here lately and how far, so that it can go on without the phone. */
final class Recents {
    static final String PREFIX = "recent:";
    private static final String NAME = "recents";
    private static final int MOST = 8;
    private static final String[] KEPT = {"title", "url", "headers", "mime", "suburl", "submime", "submap", "subdelay",
            "skips", "autoskip", "chapters", "track"};

    private final SharedPreferences prefs;

    Recents(SharedPreferences prefs) {
        this.prefs = prefs;
    }

    private List<JSONObject> all() {
        List<JSONObject> list = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(prefs.getString(NAME, "[]"));
            for (int i = 0; i < a.length(); i++) list.add(a.getJSONObject(i));
        } catch (JSONException e) {
            list.clear();
        }
        return list;
    }

    /** Remembers how far a video got, or forgets it once it is over. */
    void save(Map<String, String> video, long position, long duration) {
        String title = video.get("title");
        if (title == null || title.isEmpty() || video.get("url") == null) return;
        List<JSONObject> list = all();
        for (Iterator<JSONObject> i = list.iterator(); i.hasNext(); ) {
            if (title.equals(i.next().optString("title"))) i.remove();
        }
        if (duration <= 0 || position < duration * 0.94) {
            try {
                JSONObject o = new JSONObject();
                for (String k : KEPT) {
                    if (video.get(k) != null) o.put(k, video.get(k));
                }
                o.put("at", position).put("of", Math.max(0, duration));
                list.add(0, o);
            } catch (JSONException e) {
                return;
            }
        }
        JSONArray a = new JSONArray();
        for (int i = 0; i < Math.min(MOST, list.size()); i++) a.put(list.get(i));
        prefs.edit().putString(NAME, a.toString()).apply();
    }

    /** Rows for the {@link Library}. */
    String rows() {
        StringBuilder b = new StringBuilder();
        List<JSONObject> list = all();
        for (int i = 0; i < list.size(); i++) {
            JSONObject o = list.get(i);
            long of = o.optLong("of");
            b.append("f\t").append(PREFIX).append(i).append('\t')
                    .append(o.optString("title").replace('\t', ' ').replace('\n', ' ')).append('\t')
                    .append("Continue at ").append(Controls.clock(o.optLong("at")))
                    .append(of > 0 ? " of " + Controls.clock(of) : "").append('\n');
        }
        return b.toString();
    }

    /** The message that plays it again, or null. */
    Map<String, String> load(String id) {
        List<JSONObject> list = all();
        int i = Integer.parseInt(id.substring(PREFIX.length()));
        if (i >= list.size()) return null;
        JSONObject o = list.get(i);
        Map<String, String> m = new TreeMap<>();
        for (String k : KEPT) {
            if (o.has(k)) m.put(k, o.optString(k));
        }
        m.put("key", "/recent-" + System.currentTimeMillis());
        m.put("start", Long.toString(Math.max(0, o.optLong("at") - 5000)));
        m.put("offset", "0");
        m.put("duration", Long.toString(o.optLong("of")));
        m.put("fps", "0");
        m.put("how", "Original stream, untouched");
        m.put("audio", "-1");
        m.put("text", "-1");
        return m;
    }
}

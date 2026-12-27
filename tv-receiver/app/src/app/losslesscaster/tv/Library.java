package app.losslesscaster.tv;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The list of folders and videos shared by the PC. */
final class Library extends ListView {
    interface Listener {
        void browse(String id);
        void open(String id);
    }

    static final class Row {
        final boolean folder;
        final String id;
        final String title;
        final String info;

        Row(String[] f) {
            folder = "d".equals(f[0]);
            id = f[1];
            title = f[2];
            info = f.length > 3 ? f[3] : "";
        }
    }

    private final List<Row> rows = new ArrayList<>();
    private final Map<String, Integer> places = new HashMap<>(); // where you were in each folder
    private final float density;
    private String folder = "";
    private String parent;

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override public int getCount() {
            return rows.size();
        }

        @Override public Object getItem(int i) {
            return rows.get(i);
        }

        @Override public long getItemId(int i) {
            return i;
        }

        @Override public View getView(int i, View old, ViewGroup group) {
            LinearLayout box = (LinearLayout) old;
            if (box == null) {
                box = new LinearLayout(getContext());
                box.setOrientation(LinearLayout.VERTICAL);
                box.setPadding(dp(20), dp(10), dp(20), dp(10));
                TextView title = new TextView(getContext());
                title.setTextSize(18);
                title.setTextColor(Color.WHITE);
                title.setMaxLines(2);
                TextView info = new TextView(getContext());
                info.setTextSize(13);
                info.setTextColor(0xFF9AA4B2);
                box.addView(title);
                box.addView(info);
            }
            Row r = rows.get(i);
            ((TextView) box.getChildAt(0)).setText(r.title);
            TextView info = (TextView) box.getChildAt(1);
            info.setText(r.info);
            info.setVisibility(r.info.isEmpty() ? GONE : VISIBLE);
            return box;
        }
    };

    Library(Context c, Listener listener) {
        super(c);
        density = getResources().getDisplayMetrics().density;
        setAdapter(adapter);
        setSelector(new ColorDrawable(0x55FFB454));
        setDrawSelectorOnTop(false);
        setDivider(new ColorDrawable(0x22FFFFFF));
        setDividerHeight(1);
        setVerticalScrollBarEnabled(false);
        setOnItemClickListener((list, view, i, id) -> {
            if (i >= rows.size()) return;
            places.put(folder, i);
            Row r = rows.get(i);
            if (r.folder) listener.browse(r.id);
            else listener.open(r.id);
        });
    }

    private int dp(int v) {
        return Math.round(v * density);
    }

    /** Items arrive one per line as: d or f, id, title, details; separated by tabs. */
    void show(String id, String parentId, String items) {
        folder = id;
        parent = parentId;
        rows.clear();
        for (String line : items.split("\n")) {
            String[] f = line.split("\t", -1);
            if (f.length >= 3) rows.add(new Row(f));
        }
        adapter.notifyDataSetChanged();
        Integer place = places.get(id);
        setSelection(place != null && place < rows.size() ? place : 0);
    }

    String folder() {
        return folder;
    }

    /** The folder above this one, or null at the top. */
    String parent() {
        return parent;
    }
}

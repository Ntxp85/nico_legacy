package com.xp.nicoics;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.AsyncTask;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;

import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends Activity {
    private TextView status;
    private EditText queryEdit;
    private Spinner sortSpinner;
    private CheckBox tagModeBox;
    private static final String[] SORT_KEYS = {"-_score", "-startTime", "-viewCounter", "-commentCounter", "-mylistCounter"};
    private ArrayList<JSONObject> items = new ArrayList<JSONObject>();
    private VideoAdapter adapter;
    private HashMap<String, Bitmap> thumbCache = new HashMap<>();

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.main);
        Net.init(this);
        status = findViewById(R.id.status);
        queryEdit = findViewById(R.id.query);
        sortSpinner = findViewById(R.id.sort_spinner);
        tagModeBox = findViewById(R.id.tag_mode);
        ArrayAdapter<String> sortAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, Res.array(R.array.sort_labels));
        sortAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sortSpinner.setAdapter(sortAdapter);
        ListView list = findViewById(R.id.list);
        adapter = new VideoAdapter(this);
        list.setAdapter(adapter);
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> parent, View v, int pos, long id) {
                JSONObject o = items.get(pos);
                Intent i = new Intent(MainActivity.this, DetailActivity.class);
                i.putExtra("id", o.optString("contentId"));
                i.putExtra("title", o.optString("title"));
                i.putExtra("thumb", o.optString("thumbnailUrl"));
                startActivity(i);
            }
        });
        (findViewById(R.id.search)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                int pos = sortSpinner.getSelectedItemPosition();
                String sort = (pos >= 0 && pos < SORT_KEYS.length) ? SORT_KEYS[pos] : "";
                runSearch(queryEdit.getText().toString().trim(), sort, tagModeBox.isChecked());
            }
        });
        (findViewById(R.id.ranking)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { runRanking(); }
        });
        (findViewById(R.id.id_open)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String raw = ((EditText) findViewById(R.id.id_input)).getText().toString();
                String vid = extractVideoId(raw);
                if (vid == null) {
                    setStatus(getString(R.string.status_video_id_not_found));
                    return;
                }
                Intent i = new Intent(MainActivity.this, DetailActivity.class);
                i.putExtra("id", vid);
                i.putExtra("title", vid);
                startActivity(i);
            }
        });
        (findViewById(R.id.login)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (GuestHttps.hasCookie("user_session")) {
                    Net.clearLogin(MainActivity.this);
                    refreshLoginLabel();
                    setStatus(getString(R.string.status_logged_out));
                } else {
                    startActivity(new Intent(MainActivity.this, LoginActivity.class));
                }
            }
        });
        refreshLoginLabel();
    }

    @Override protected void onResume() {
        super.onResume();
        refreshLoginLabel();
    }

    private void refreshLoginLabel() {
        Button b = findViewById(R.id.login);
        if (b == null) return;
        boolean in = GuestHttps.hasCookie("user_session");
        b.setText(in ? R.string.action_logout : R.string.action_login);
        TextView ls = findViewById(R.id.login_status);
        if (ls != null) {
            ls.setText(in ? R.string.login_status_member : R.string.login_status_guest_detail);
        }
    }

    private void setStatus(String s) { status.setText(s); }

    /** Extract a video id (sm/nm/so... + digits) from free text or a watch URL.
     *  Bare digits are treated as an sm number. Returns null when none is found. */
    static String extractVideoId(String s) {
        if (s == null) return null;
        s = s.trim().toLowerCase();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (Character.isLetter(c)) {
                int j = i;
                while (j < s.length() && Character.isLetter(s.charAt(j)) && j - i < 2) j++;
                int k = j;
                while (k < s.length() && Character.isDigit(s.charAt(k))) k++;
                if (k > j) return s.substring(i, k);
                i = j;
            } else if (Character.isDigit(c)) {
                int k = i;
                while (k < s.length() && Character.isDigit(s.charAt(k))) k++;
                if (k - i >= 5) return "sm" + s.substring(i, k);
                i = k;
            } else {
                i++;
            }
        }
        return null;
    }

    private void runSearch(String q, String sort, boolean tagMode) {
        if (q.length() == 0) { setStatus(getString(R.string.status_query_required)); return; }
        setStatus(getString(R.string.status_searching));
        new FetchTask(false).execute(q, sort, tagMode ? "1" : "0");
    }

    private void runRanking() {
        setStatus(getString(R.string.status_fetching_ranking));
        new FetchTask(true).execute("", "-viewCounter");
    }

    private class FetchTask extends AsyncTask<String, Void, String> {
        private boolean ranking;
        private String error;
        FetchTask(boolean ranking) { this.ranking = ranking; }
        protected String doInBackground(String... args) {
            try {
                String url = ranking ? Net.rankingUrl() : Net.searchUrl(args[0], args[1], args.length > 2 && "1".equals(args[2]));
                return Net.httpGet(url);
            } catch (Exception e) { error = e.toString(); return null; }
        }
        protected void onPostExecute(String result) {
            if (result == null) {
                setStatus(getString(R.string.status_fetch_failed, error));
                return;
            }
            try {
                JSONObject root = new JSONObject(result);
                JSONArray data = root.getJSONArray("data");
                items.clear();
                for (int i = 0; i < data.length(); i++) items.add(data.getJSONObject(i));
                adapter.notifyDataSetChanged();
                int total = root.optJSONObject("meta") != null ? root.getJSONObject("meta").optInt("totalCount", items.size()) : items.size();
                setStatus(getString(R.string.status_results, items.size(), total, GuestHttps.lastAttemptInfo));
            } catch (Exception e) { setStatus(getString(R.string.status_parse_failed, String.valueOf(e))); }
        }
    }

    private class VideoAdapter extends ArrayAdapter<JSONObject> {
        VideoAdapter(Context ctx) { super(ctx, R.layout.row, items); }
        @Override public View getView(int pos, View convert, ViewGroup parent) {
            View v = convert;
            if (v == null) v = getLayoutInflater().inflate(R.layout.row, parent, false);
            JSONObject o = items.get(pos);
            ((TextView) v.findViewById(R.id.title)).setText(o.optString("title"));
            String startTime = o.optString("startTime");
            String meta = getString(R.string.row_meta,
                    o.optString("contentId"),
                    Net.fmtCount(o.optLong("viewCounter")),
                    Net.fmtCount(o.optLong("commentCounter")),
                    Net.fmtLength(o.optInt("lengthSeconds")),
                    startTime.replace('T', ' ').substring(0, Math.min(16, startTime.length())));
            ((TextView) v.findViewById(R.id.meta)).setText(meta);
            ImageView iv = (ImageView) v.findViewById(R.id.thumb);
            String thumb = o.optString("thumbnailUrl");
            iv.setTag(thumb);
            Bitmap cached = thumbCache.get(thumb);
            if (cached != null) iv.setImageBitmap(cached); else { iv.setImageBitmap(null); loadThumb(thumb, iv); }
            return v;
        }
    }

    private void loadThumb(final String thumbUrl, final ImageView iv) {
        new AsyncTask<Void, Void, Bitmap>() {
            protected Bitmap doInBackground(Void... a) {
                try { return Net.fetchBitmap(thumbUrl); } catch (Exception e) { return null; }
            }
            protected void onPostExecute(Bitmap b) {
                if (b != null) {
                    thumbCache.put(thumbUrl, b);
                    if (thumbUrl.equals(iv.getTag())) iv.setImageBitmap(b);
                }
            }
        }.execute();
    }
}

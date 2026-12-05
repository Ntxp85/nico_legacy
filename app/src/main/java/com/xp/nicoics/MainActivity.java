package com.xp.nicoics;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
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
    private HashMap<String, Bitmap> thumbCache = new HashMap<String, Bitmap>();

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        Lang.apply(this);
        setContentView(R.layout.main);
        Net.init(this);
        status = (TextView) findViewById(R.id.status);
        queryEdit = (EditText) findViewById(R.id.query);
        sortSpinner = (Spinner) findViewById(R.id.sort_spinner);
        tagModeBox = (CheckBox) findViewById(R.id.tag_mode);
        ArrayAdapter<String> sortAdapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item,
                getResources().getStringArray(R.array.sort_labels));
        sortAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sortSpinner.setAdapter(sortAdapter);
        ListView list = (ListView) findViewById(R.id.list);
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
        ((Button) findViewById(R.id.search)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                int pos = sortSpinner.getSelectedItemPosition();
                String sort = (pos >= 0 && pos < SORT_KEYS.length) ? SORT_KEYS[pos] : "";
                runSearch(queryEdit.getText().toString().trim(), sort, tagModeBox.isChecked());
            }
        });
        ((Button) findViewById(R.id.ranking)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { runRanking(); }
        });
        ((Button) findViewById(R.id.id_open)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String raw = ((EditText) findViewById(R.id.id_input)).getText().toString();
                String vid = extractVideoId(raw);
                if (vid == null) {
                    setStatus("動画IDが見つかりません (例: sm12345678)");
                    return;
                }
                Intent i = new Intent(MainActivity.this, DetailActivity.class);
                i.putExtra("id", vid);
                i.putExtra("title", vid);
                startActivity(i);
            }
        });
        ((Button) findViewById(R.id.login)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (GuestHttps.hasCookie("user_session")) {
                    Net.clearLogin(MainActivity.this);
                    refreshLoginLabel();
                    setStatus("ログアウトしました");
                } else {
                    startActivity(new Intent(MainActivity.this, LoginActivity.class));
                }
            }
        });
        ((Button) findViewById(R.id.lang_button)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showLanguagePicker(); }
        });
        refreshLangLabel();
        refreshLoginLabel();
    }

    /** Language picker: first entry follows the device locale, the rest
     *  are fixed self-names. Saving restarts this activity so the new
     *  locale applies to the whole UI (other activities apply it in
     *  their own onCreate via Lang.apply). */
    private void showLanguagePicker() {
        final String[] items = new String[Lang.CODES.length];
        items[0] = getString(R.string.lang_system);
        for (int i = 1; i < Lang.CODES.length; i++) items[i] = Lang.NAMES[i];
        new AlertDialog.Builder(this)
            .setTitle(getString(R.string.language))
            .setItems(items, new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface dialog, int which) {
                    Lang.save(MainActivity.this, Lang.CODES[which]);
                    Intent i = new Intent(MainActivity.this, MainActivity.class);
                    i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    startActivity(i);
                    finish();
                }
            })
            .show();
    }

    private void refreshLangLabel() {
        Button b = (Button) findViewById(R.id.lang_button);
        if (b == null) return;
        b.setText(getString(R.string.language) + ": " + Lang.displayName(this, Lang.load(this)));
    }

    @Override protected void onResume() {
        super.onResume();
        refreshLangLabel();
        refreshLoginLabel();
    }

    private void refreshLoginLabel() {
        Button b = (Button) findViewById(R.id.login);
        if (b == null) return;
        boolean in = GuestHttps.hasCookie("user_session");
        b.setText(getString(in ? R.string.logout : R.string.login));
        TextView ls = (TextView) findViewById(R.id.login_status);
        if (ls != null) ls.setText(in ? "ログイン中 (限定動画も再生可)" : "ゲストモード (通常動画は再生可)");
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
        if (q.length() == 0) { setStatus("検索ワードを入れてください"); return; }
        setStatus("検索中... (単体・内蔵TLSで接続)");
        new FetchTask(false).execute(q, sort, tagMode ? "1" : "0");
    }

    private void runRanking() {
        setStatus("ランキング取得中... (直近7日・再生数順)");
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
                setStatus("取得失敗: " + error);
                return;
            }
            try {
                JSONObject root = new JSONObject(result);
                JSONArray data = root.getJSONArray("data");
                items.clear();
                for (int i = 0; i < data.length(); i++) items.add(data.getJSONObject(i));
                adapter.notifyDataSetChanged();
                int total = root.optJSONObject("meta") != null ? root.getJSONObject("meta").optInt("totalCount", items.size()) : items.size();
                setStatus(items.size() + "件表示 (全" + total + "件) [" + GuestHttps.lastAttemptInfo + "]");
            } catch (Exception e) { setStatus("解析失敗: " + e); }
        }
    }

    private class VideoAdapter extends ArrayAdapter<JSONObject> {
        VideoAdapter(Context ctx) { super(ctx, R.layout.row, items); }
        @Override public View getView(int pos, View convert, ViewGroup parent) {
            View v = convert;
            if (v == null) v = getLayoutInflater().inflate(R.layout.row, parent, false);
            JSONObject o = items.get(pos);
            ((TextView) v.findViewById(R.id.title)).setText(o.optString("title"));
            String meta = o.optString("contentId")
                    + "  再生:" + Net.fmtCount(o.optLong("viewCounter"))
                    + "  コメ:" + Net.fmtCount(o.optLong("commentCounter"))
                    + "  " + Net.fmtLength(o.optInt("lengthSeconds"))
                    + "  " + o.optString("startTime").replace('T', ' ').substring(0, Math.min(16, o.optString("startTime").length()));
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

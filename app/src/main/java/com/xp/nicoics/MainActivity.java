package com.xp.nicoics;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.AsyncTask;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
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
import java.io.File;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends Activity {
    private static final String TAG = "NicoSearch";
    private static final int SORT_VIEW = 0;
    private EditText queryEdit;
    private Spinner sortSpinner;
    private CheckBox tagModeBox;
    private static final String[] SORT_KEYS = {"-viewCounter", "-startTime", "-commentCounter", "-mylistCounter"};
    private int lastSortPos = -1;
    private String lastQuery;
    private boolean lastTagMode;
    private boolean suppressPageInput;
    private final Handler pageHandler = new Handler(Looper.getMainLooper());
    private Runnable pageJump;
    private int pageIndex = 0;
    private int pageCount = 1;
    private int totalHits = 0;
    private boolean lastWasRanking;
    private ArrayList<JSONObject> items = new ArrayList<JSONObject>();
    private VideoAdapter adapter;
    private HashMap<String, Bitmap> thumbCache = new HashMap<>();
    private final HashSet<String> thumbPending = new HashSet<>();
    private static final int THUMB_CACHE_MAX = 200;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.main);
        Net.init(this);
        queryEdit = findViewById(R.id.query);
        sortSpinner = findViewById(R.id.sort_spinner);
        tagModeBox = findViewById(R.id.tag_mode);
        ArrayAdapter<String> sortAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, Res.array(R.array.sort_labels));
        sortAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sortSpinner.setAdapter(sortAdapter);
        sortSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (pos == lastSortPos) return;
                lastSortPos = pos;
                resortCurrentResults();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        ListView list = findViewById(R.id.list);
        adapter = new VideoAdapter(this);
        list.setAdapter(adapter);
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> parent, View v, int pos, long id) {
                JSONObject o = items.get(pos);
                Intent i = new Intent(MainActivity.this, DetailActivity.class);
                i.putExtra("id", o.optString("contentId"));
                i.putExtra("title", Text.unescape(o.optString("title")));
                i.putExtra("thumb", o.optString("thumbnailUrl"));
                startActivity(i);
            }
        });
        (findViewById(R.id.search)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                hideKeyboard();
                startNewSearch();
            }
        });
        queryEdit.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_SEARCH
                        || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                            && event.getAction() == KeyEvent.ACTION_DOWN)) {
                    startNewSearch();
                    hideKeyboardKeepingFocus(queryEdit);
                    return true;
                }
                return false;
            }
        });
        (findViewById(R.id.id_open)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                hideKeyboard();
                openVideoIdInput();
            }
        });
        ((EditText) findViewById(R.id.id_input)).setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_GO
                        || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                            && event.getAction() == KeyEvent.ACTION_DOWN)) {
                    hideKeyboard();
                    openVideoIdInput();
                    return true;
                }
                return false;
            }
        });
        (findViewById(R.id.prev_page)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { goToPage(pageIndex - 1); }
        });
        (findViewById(R.id.next_page)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { goToPage(pageIndex + 1); }
        });
        final EditText pageInput = findViewById(R.id.page_input);
        pageInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                if (suppressPageInput) return;
                String text = s.toString();
                if (text.length() == 0) return;
                int want;
                try {
                    want = Integer.parseInt(text);
                    } catch (Exception ignored) { return;
                }
                int clamped = Math.max(1, Math.min(pageCount, want));
                if (clamped != want) {
                    suppressPageInput = true;
                    s.replace(0, s.length(), String.valueOf(clamped));
                    suppressPageInput = false;
                }
                final int target = clamped - 1;
                pageHandler.removeCallbacks(pageJump);
                pageJump = new Runnable() {
                    @Override public void run() {
                        if (target != pageIndex) goToPage(target);
                    }
                };
                pageHandler.postDelayed(pageJump, 500);
            }
        });
        pageInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                hideKeyboard();
                return true;
            }
        });
        refreshLoginLabel();
        clearInitialFocus();
        if (saved == null && !hasTagSearchIntent(getIntent())) runRanking();
        handleTagSearchIntent(getIntent());
    }

    private void clearInitialFocus() {
        View root = findViewById(android.R.id.content);
        if (root != null) {
            root.setFocusableInTouchMode(true);
            root.requestFocus();
        }
    }

    private static boolean hasTagSearchIntent(Intent intent) {
        if (intent == null) return false;
        String tag = intent.getStringExtra("search_tag");
        return tag != null && tag.length() > 0;
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleTagSearchIntent(intent);
    }

    private void handleTagSearchIntent(Intent intent) {
        if (intent == null) return;
        String tag = intent.getStringExtra("search_tag");
        if (tag == null || tag.length() == 0) return;
        intent.removeExtra("search_tag");
        queryEdit.setText(tag);
        tagModeBox.setChecked(true);
        int pos = sortSpinner.getSelectedItemPosition();
        String sort = (pos >= 0 && pos < SORT_KEYS.length) ? SORT_KEYS[pos] : "";
        runSearch(tag, sort, true);
    }

    @Override public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.main, menu);
        return true;
    }

    @Override public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == R.id.menu_account) {
            showAccountMenu();
            return true;
        }
        if (item.getItemId() == R.id.menu_clear_cache) {
            confirmClearCache();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    @Override protected void onResume() {
        super.onResume();
        refreshLoginLabel();
    }

    private void refreshLoginLabel() {
    }

    private void confirmClearCache() {
        final File dir = getCacheDir();
        final long bytes = PlayerEngine.cacheBytes(dir);
        if (bytes == 0) {
            showWarning(getString(R.string.cache_empty));
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.cache_clear_title)
                .setMessage(getString(R.string.cache_clear_message, formatSize(bytes)))
                .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        long freed = PlayerEngine.clearCache(dir);
                        showWarning(getString(R.string.cache_cleared, formatSize(freed)));
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static String formatSize(long bytes) {
        if (bytes >= 1024L * 1024L) return (bytes / (1024L * 1024L)) + " MB";
        if (bytes >= 1024L) return (bytes / 1024L) + " KB";
        return bytes + " B";
    }

    private void showAccountMenu() {
        final boolean loggedIn = GuestHttps.hasCookie("user_session");

        View body = getLayoutInflater().inflate(R.layout.dialog_account, null);
        final EditText input = (EditText) body.findViewById(R.id.session_input);
        if (loggedIn) input.setText(GuestHttps.getCookie("user_session"));
        Button save = (Button) body.findViewById(R.id.session_save);
        Button other = (Button) body.findViewById(R.id.session_other);
        other.setText(loggedIn ? R.string.account_logout : R.string.account_close);
        ViewGroup row = (ViewGroup) save.getParent();
        row.removeAllViews();
        row.addView(other);
        row.addView(save);

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.account_title)
                .setView(body)
                .create();

        save.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                applySession(input.getText().toString());
                dialog.dismiss();
            }
        });
        other.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (loggedIn) {
                    Net.clearLogin(MainActivity.this);
                    setStatus(getString(R.string.status_logged_out));
                }
                dialog.dismiss();
            }
        });
        dialog.show();
    }

    private void applySession(String raw) {
        String value = Text.extractCookieValue(raw, "user_session");
        if (value == null) value = raw.trim();
        if (value.length() == 0) {
            Net.clearLogin(this);
            setStatus(getString(R.string.status_logged_out));
            return;
        }
        GuestHttps.setCookie("user_session", value);
        WatchApi.forgetPremium();
        Net.saveCookies(this);
        setStatus(getString(R.string.session_checking));
        runRankingPage(0);
    }

    private void hideKeyboard() {
        View focus = getCurrentFocus();
        if (focus == null) return;
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
    }

    private void hideKeyboardKeepingFocus(final EditText keep) {
        hideKeyboard();
        keep.post(new Runnable() {
            @Override public void run() { keep.requestFocus(); }
        });
    }

    private void startNewSearch() {
        int pos = sortSpinner.getSelectedItemPosition();
        String sort = (pos >= 0 && pos < SORT_KEYS.length) ? SORT_KEYS[pos] : "";
        runSearch(queryEdit.getText().toString().trim(), sort, tagModeBox.isChecked());
    }

    private void openVideoIdInput() {
        String raw = ((EditText) findViewById(R.id.id_input)).getText().toString();
        String vid = extractVideoId(raw);
        if (vid == null) {
            showWarning(getString(R.string.status_video_id_not_found));
            return;
        }
        Intent i = new Intent(MainActivity.this, DetailActivity.class);
        i.putExtra("id", vid);
        i.putExtra("title", vid);
        startActivity(i);
    }

    private void setStatus(String s) {
        TextView counts = findViewById(R.id.counts);
        if (counts != null) counts.setText(s);
    }

    static String extractVideoId(String s) {
        if (s == null) return null;
        s = s.trim().toLowerCase(Locale.US);
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (isAsciiLetter(c)) {
                int j = i;
                while (j < s.length() && isAsciiLetter(s.charAt(j)) && j - i < 2) j++;
                int k = j;
                while (k < s.length() && isAsciiDigit(s.charAt(k))) k++;
                if (k > j) return s.substring(i, k);
                i = j;
            } else if (isAsciiDigit(c)) {
                int k = i;
                while (k < s.length() && isAsciiDigit(s.charAt(k))) k++;
                if (k - i >= 5) return "sm" + s.substring(i, k);
                i = k;
            } else {
                i++;
            }
        }
        return null;
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isAsciiDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private void runSearch(String q, String sort, boolean tagMode) {
        runSearchPage(q, sort, tagMode, 0);
    }

    private void runSearchPage(String q, String sort, boolean tagMode, int page) {
        if (q.length() == 0) {
            runRankingPage(page);
            return;
        }
        pageIndex = page;
        lastWasRanking = false;
        syncSortPosTo(sort);
        lastQuery = q;
        lastTagMode = tagMode;
        setStatus(getString(R.string.status_searching));
        new FetchTask(false).execute(q, sort, tagMode ? "1" : "0", String.valueOf(page));
    }

    private void resortCurrentResults() {
        int pos = sortSpinner.getSelectedItemPosition();
        if (pos < 0 || pos >= SORT_KEYS.length) return;
        if (lastQuery == null) return;
        runSearch(lastQuery, SORT_KEYS[pos], lastTagMode);
    }

    private void syncSortPosTo(String sort) {
        for (int i = 0; i < SORT_KEYS.length; i++) {
            if (SORT_KEYS[i].equals(sort)) {
                lastSortPos = i;
                return;
            }
        }
    }

    private void runRanking() {
        runRankingPage(0);
    }

    private void runRankingPage(int page) {
        setStatus(getString(R.string.status_fetching_ranking));
        lastSortPos = SORT_VIEW;
        pageIndex = page;
        lastWasRanking = true;
        new FetchTask(true).execute("", "-viewCounter", "0", String.valueOf(page));
    }

    private void goToPage(int page) {
        if (page < 0 || page >= pageCount) return;
        hideKeyboard();
        if (lastWasRanking) {
            runRankingPage(page);
        } else if (lastQuery != null) {
            int pos = sortSpinner.getSelectedItemPosition();
            String sort = (pos >= 0 && pos < SORT_KEYS.length) ? SORT_KEYS[pos] : "";
            runSearchPage(lastQuery, sort, lastTagMode, page);
        }
    }

    private class FetchTask extends AsyncTask<String, Void, String> {
        private final boolean ranking;
        private String error;
        private boolean canPlayPaid;
        FetchTask(boolean ranking) { this.ranking = ranking; }

        protected String doInBackground(String... args) {
            canPlayPaid = WatchApi.isPremium();
            int page = (args.length > 3) ? parseInt(args[3]) : 0;
            int offset = page * Net.PAGE_SIZE;
            try {
                if (ranking) return Net.fetchRanking(page, canPlayPaid);
                String url = Net.searchUrl(args[0], args[1], args.length > 2 && "1".equals(args[2]), offset);
                return Net.httpGet(url);
            } catch (Exception e) {
                error = Text.errorName(e);
                return null;
            }
        }

        protected void onPostExecute(String result) {
            if (result == null) {
                showWarning(GuestHttps.hasCookie("user_session")
                        ? getString(R.string.status_fetch_failed_session, error)
                        : getString(R.string.status_fetch_failed, error));
                return;
            }
            try {
                JSONObject root = new JSONObject(result);
                JSONArray data = root.getJSONArray("data");
                items.clear();
                int skipped = 0;
                for (int i = 0; i < data.length() && items.size() < Net.PAGE_SIZE; i++) {
                    JSONObject o = data.getJSONObject(i);
                    if (!canPlayPaid && WatchApi.isPaidOnly(o.optString("contentId"))) {
                        skipped++;
                        continue;
                    }
                    items.add(o);
                }
                adapter.notifyDataSetChanged();

                JSONObject meta = root.optJSONObject("meta");
                totalHits = (meta != null) ? meta.optInt("totalCount", items.size()) : items.size();
                int perPage = ranking ? Net.PAGE_SIZE : Net.FETCH_SIZE;
                pageCount = Math.max(1, (totalHits + perPage - 1) / perPage);
                if (pageIndex >= pageCount) pageIndex = pageCount - 1;

                TextView counts = findViewById(R.id.counts);
                if (counts != null) {
                    counts.setText(getString(R.string.status_results, Text.group(items.size()), Text.group(totalHits)));
                }
                updatePager();
            } catch (Exception e) {
                showWarning(getString(R.string.status_parse_failed, Text.errorName(e)));
            }
        }
    }

    private void showWarning(String message) {
        if (isFinishing()) return;
        new AlertDialog.Builder(this)
                .setTitle(R.string.dialog_warning_title)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s);
            } catch (Exception ignored) { return 0;
        }
    }

    private void updatePager() {
        View pager = findViewById(R.id.pager);
        if (pager == null) return;
        if (pageCount <= 1) {
            pager.setVisibility(View.GONE);
            return;
        }
        pager.setVisibility(View.VISIBLE);
        EditText input = findViewById(R.id.page_input);
        if (input != null && !input.hasFocus()) {
            String shown = String.valueOf(pageIndex + 1);
            if (!shown.equals(input.getText().toString())) {
                suppressPageInput = true;
                input.setText(shown);
                suppressPageInput = false;
            }
        }
        TextView total = findViewById(R.id.page_total);
        if (total != null) total.setText(getString(R.string.page_total, Text.group(pageCount)));
        Button prev = findViewById(R.id.prev_page);
        Button next = findViewById(R.id.next_page);
        if (prev != null) prev.setEnabled(pageIndex > 0);
        if (next != null) next.setEnabled(pageIndex < pageCount - 1);
    }

    private class VideoAdapter extends ArrayAdapter<JSONObject> {
        VideoAdapter(Context ctx) { super(ctx, R.layout.row, items); }
        @Override public View getView(int pos, View convert, ViewGroup parent) {
            View v = convert;
            if (v == null) v = getLayoutInflater().inflate(R.layout.row, parent, false);
            JSONObject o = items.get(pos);
            ((TextView) v.findViewById(R.id.title)).setText(Text.unescape(o.optString("title")));

            long userId = o.optLong("userId", 0);
            String contentId = o.optString("contentId");
            ((TextView) v.findViewById(R.id.author)).setText(
                    (userId > 0) ? getString(R.string.row_ids, String.valueOf(userId), contentId)
                                 : contentId);

            ((TextView) v.findViewById(R.id.meta)).setText(getString(R.string.row_meta,
                    Text.group(o.optLong("viewCounter")), Text.formatPosted(o.optString("startTime")),
                    Text.group(o.optLong("commentCounter"))));
            ImageView iv = (ImageView) v.findViewById(R.id.thumb);
            String thumb = o.optString("thumbnailUrl");
            iv.setTag(thumb);
            Bitmap cached = thumbCache.get(thumb);
            if (cached != null) iv.setImageBitmap(cached); else {
                iv.setImageBitmap(null);
                loadThumb(thumb, iv);
            }
            return v;
        }
    }

    private void loadThumb(final String thumbUrl, final ImageView iv) {
        if (thumbPending.contains(thumbUrl)) return;
        thumbPending.add(thumbUrl);
        new AsyncTask<Void, Void, Bitmap>() {
            protected Bitmap doInBackground(Void... a) {
                try {
                    return Net.fetchBitmap(thumbUrl);
                    } catch (Exception ignored) { return null;
                }
            }
            protected void onPostExecute(Bitmap b) {
                thumbPending.remove(thumbUrl);
                if (b != null) {
                    if (thumbCache.size() >= THUMB_CACHE_MAX) thumbCache.clear();
                    thumbCache.put(thumbUrl, b);
                    if (thumbUrl.equals(iv.getTag())) iv.setImageBitmap(b);
                }
            }
        }.executeOnExecutor(AsyncTask.SERIAL_EXECUTOR);
    }
}

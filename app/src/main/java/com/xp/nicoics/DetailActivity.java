package com.xp.nicoics;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.AsyncTask;
import android.os.Bundle;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.method.LinkMovementMethod;
import android.text.style.ClickableSpan;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;

import org.json.JSONObject;

public class DetailActivity extends Activity {
    private String id, thumb;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.detail);
        Net.init(this);
        id = getIntent().getStringExtra("id");
        thumb = getIntent().getStringExtra("thumb");
        ((TextView) findViewById(R.id.title)).setText(getIntent().getStringExtra("title"));
        ((TextView) findViewById(R.id.meta)).setText(getString(R.string.detail_meta_loading, id));
        final Button watch = (Button) findViewById(R.id.watch);
        watch.setEnabled(false);
        watch.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!watch.isEnabled()) return;
                Intent i = new Intent(DetailActivity.this, PlayerActivity.class);
                i.putExtra("video_id", id);
                i.putExtra("title", getIntent().getStringExtra("title"));
                startActivity(i);
            }
        });
        new AsyncTask<Void, Void, JSONObject>() {
            private String error;
            private String richDesc;
            protected JSONObject doInBackground(Void... a) {
                try {
                    richDesc = WatchApi.fetchDescription(id);
                } catch (Throwable ignored) {;
                }
                try {
                    return Net.fetchThumbInfo(id);
                } catch (Exception e) { error = Text.errorName(e);
                    return null;
                }
            }
            protected void onPostExecute(JSONObject o) {
                TextView meta = findViewById(R.id.meta);
                TextView desc = findViewById(R.id.desc);
                if (o == null) {
                    meta.setText(getString(R.string.detail_meta_failed, id, error));
                    showFetchFailedDialog(error);
                    return;
                }
                ((Button) findViewById(R.id.watch)).setEnabled(true);
                ((TextView) findViewById(R.id.title)).setText(Text.unescape(o.optString("title")));
                final String metaText = getString(R.string.detail_meta, id,
                        Text.group(o.optLong("viewCounter")), Text.group(o.optLong("commentNum")),
                        Text.group(o.optLong("mylistCounter")), o.optString("length"),
                        Text.formatPosted(o.optString("startTime")));
                meta.setText(metaText);
                TextView tagsView = (TextView) findViewById(R.id.tags);
                tagsView.setText(tagLinks(o.optJSONArray("tagList"), Text.unescape(o.optString("tags"))));
                tagsView.setMovementMethod(LinkMovementMethod.getInstance());
                String source = (richDesc != null) ? richDesc : o.optString("description");
                String text = Text.clean(source);
                desc.setText(linkify(text));
                desc.setMovementMethod(LinkMovementMethod.getInstance());
                final String t = o.optString("thumbnailUrl", thumb);
                new AsyncTask<Void, Void, Bitmap>() {
                    protected Bitmap doInBackground(Void... a) {
                        try {
                            return Net.fetchLargeBitmap(t);
                        } catch (Throwable ignored) {
                            return null;
                        }
                    }
                    protected void onPostExecute(Bitmap b) {
                        if (b == null) return;
                        ImageView iv = (ImageView) findViewById(R.id.thumb);
                        iv.setImageBitmap(b);
                    }
                }.execute();
            }
        }.execute();
    }

    private CharSequence tagLinks(org.json.JSONArray list, String flat) {
        if (list == null || list.length() == 0) {
            return getString(R.string.detail_tags_prefix) + flat;
        }
        SpannableString span = new SpannableString(getString(R.string.detail_tags_prefix) + joinedTags(list));
        int cursor = span.length() - joinedTags(list).length();
        for (int i = 0; i < list.length(); i++) {
            final String tag = Text.unescape(list.optString(i, ""));
            if (tag.length() == 0) continue;
            int start = cursor;
            int end = cursor + tag.length();
            if (end > span.length()) break;
            span.setSpan(new ClickableSpan() {
                @Override public void onClick(View widget) {
                    openTagSearch(tag);
                }
            }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            cursor = end + SEPARATOR.length();
        }
        return span;
    }

    private static final String SEPARATOR = " / ";

    private static String joinedTags(org.json.JSONArray list) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < list.length(); i++) {
            String tag = Text.unescape(list.optString(i, ""));
            if (tag.length() == 0) continue;
            if (b.length() > 0) b.append(SEPARATOR);
            b.append(tag);
        }
        return b.toString();
    }

    private void openTagSearch(String tag) {
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        i.putExtra("search_tag", tag);
        startActivity(i);
    }

    private void showFetchFailedDialog(String reason) {
        if (isFinishing()) return;
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.detail_fetch_failed_title))
                .setMessage(getString(R.string.detail_fetch_failed_message, id, reason))
                .setCancelable(false)
                .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                        finish();
                    }
                })
                .show();
    }

    private CharSequence linkify(String text) {
        SpannableString span = new SpannableString(text);
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == 'h' || c == 'H') {
                int end = urlEnd(text, i);
                if (end > i) {
                    final String url = text.substring(i, end);
                    if (url.length() > 7) {
                        span.setSpan(new ClickableSpan() {
                            @Override public void onClick(View widget) {
                                openUrl(url);
                            }
                        }, i, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        i = end;
                        continue;
                    }
                }
            }
            int[] vid = videoIdAt(text, i);
            if (vid != null) {
                final String videoId = text.substring(vid[0], vid[1]);
                span.setSpan(new ClickableSpan() {
                    @Override public void onClick(View widget) {
                        openVideo(videoId);
                    }
                }, vid[0], vid[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                i = vid[1];
                continue;
            }
            i++;
        }
        return span;
    }

    private static int urlEnd(String s, int pos) {
        if (!s.regionMatches(true, pos, "http://", 0, 7)
                && !s.regionMatches(true, pos, "https://", 0, 8)) return -1;
        if (pos > 0 && Character.isLetterOrDigit(s.charAt(pos - 1))) return -1;
        int i = pos;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c) || c == '<' || c == '>' || c == '"'
                    || c == '「' || c == '」' || c == '、' || c == '。') break;
            i++;
        }
        while (i > pos && (s.charAt(i - 1) == '.' || s.charAt(i - 1) == ','
                || s.charAt(i - 1) == ')' || s.charAt(i - 1) == ']')) {
            i--;
        }
        return (i > pos) ? i : -1;
    }

    private static int[] videoIdAt(String s, int pos) {
        if (pos + 4 > s.length()) return null;
        String head = s.substring(pos, pos + 2).toLowerCase();
        if (!"sm".equals(head) && !"so".equals(head) && !"nm".equals(head)) return null;
        if (pos > 0 && Character.isLetterOrDigit(s.charAt(pos - 1))) return null;
        int i = pos + 2;
        while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
        if (i - (pos + 2) < 2) return null;
        return new int[]{pos, i};
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception ignored) {
            ((TextView) findViewById(R.id.meta)).setText(getString(R.string.detail_link_failed, url));
        }
    }

    private void openVideo(String videoId) {
        Intent i = new Intent(this, DetailActivity.class);
        i.putExtra("id", videoId);
        startActivity(i);
    }
}

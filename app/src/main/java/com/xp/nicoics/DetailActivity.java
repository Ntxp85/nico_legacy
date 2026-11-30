package com.xp.nicoics;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.AsyncTask;
import android.os.Bundle;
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
        id = getIntent().getStringExtra("id");
        thumb = getIntent().getStringExtra("thumb");
        ((TextView) findViewById(R.id.title)).setText(getIntent().getStringExtra("title"));
        ((TextView) findViewById(R.id.meta)).setText(getString(R.string.detail_meta_loading, id));
        ((Button) findViewById(R.id.watch)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Intent i = new Intent(DetailActivity.this, PlayerActivity.class);
                i.putExtra("video_id", id);
                i.putExtra("title", getIntent().getStringExtra("title"));
                startActivity(i);
            }
        });
        new AsyncTask<Void, Void, JSONObject>() {
            private String error;
            protected JSONObject doInBackground(Void... a) {
                try { return Net.fetchThumbInfo(id); } catch (Exception e) { error = e.toString(); return null; }
            }
            protected void onPostExecute(JSONObject o) {
                TextView meta = findViewById(R.id.meta);
                TextView desc = findViewById(R.id.desc);
                if (o == null) {
                    meta.setText(getString(R.string.detail_meta_failed, id, error));
                    return;
                }
                ((TextView) findViewById(R.id.title)).setText(o.optString("title"));
                meta.setText(getString(R.string.detail_meta,
                        id,
                        Net.fmtCount(o.optLong("viewCounter")),
                        Net.fmtCount(o.optLong("commentNum")),
                        Net.fmtCount(o.optLong("mylistCounter")),
                        o.optString("length"),
                        o.optString("startTime").replace('T', ' '),
                        o.optString("tags")));
                desc.setText(o.optString("description"));
                final String t = o.optString("thumbnailUrl", thumb);
                new AsyncTask<Void, Void, Bitmap>() {
                    protected Bitmap doInBackground(Void... a) {
                        try { return Net.fetchBitmap(t); } catch (Exception e) { return null; }
                    }
                    protected void onPostExecute(Bitmap b) {
                        if (b != null) ((ImageView) findViewById(R.id.thumb)).setImageBitmap(b);
                    }
                }.execute();
            }
        }.execute();
    }
}

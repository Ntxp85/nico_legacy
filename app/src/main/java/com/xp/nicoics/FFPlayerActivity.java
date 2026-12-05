package com.xp.nicoics;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Bundle;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;

/**
 * Experimental software-decoding player (FFmpeg) for Android 2.x, where
 * the stock MediaPlayer has no MPEG-TS demuxer and rejects some H.264
 * profiles. Plays the downloaded MP4 file directly: H.264 is decoded on
 * the CPU to RGB565 and drawn on a plain View; AAC goes to AudioTrack.
 * A/V sync follows the AudioTrack playback head. No seek in this PoC.
 */
public class FFPlayerActivity extends Activity {
    private FFVideoView videoPane;
    private DanmakuView danmakuView;
    private TextView status;
    private Button playPauseButton;

    private long handle = 0;
    private int vWidth, vHeight, durationMs, audioRate;
    private boolean hasAudio;
    private Bitmap bitmap;
    private ByteBuffer rgbBuffer;
    private AudioTrack audioTrack;
    private volatile boolean running = false;
    private volatile boolean paused = false;
    private volatile boolean finished = false;
    private volatile long currentPosMs = 0;
    private Thread audioThread, videoThread;

    // audio clock bookkeeping (frames played, unwrapped)
    private long headBase = 0;
    private int lastHead = 0;
    // no-audio fallback clock
    private long wallStart = 0, firstPts = -1, pausedTotal = 0, pauseBegan = 0;

    private int framesDrawn = 0, framesDropped = 0;
    private long statWindowStart = 0;
    private int statWindowFrames = 0;

    private boolean fullscreen = false;
    private android.view.View controlsBar;
    private String videoId;
    /** Danmaku on/off switch, shared with PlayerActivity through
     *  the "nico_legacy" prefs (Quality.loadDanmakuOn). */
    private boolean danmakuOn = true;
    private Button danmakuButton;
    /** Danmaku state, always appended to the periodic status line so
     *  a fetch result (or failure) is never overwritten and lost:
     *  "弾幕取得中" / "弾幕 938件" / "弾幕失敗: <reason>". */
    private volatile String danmakuStatus = "";
    /** Light decode (frame/loop-filter skipping) as resolved from the
     *  saved setting at open time; shown in the status line. Changes
     *  to the setting apply from the next playback. */
    private boolean lightDecode = false;

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Lang.apply(this);
        // Net.init is "call from every activity": the comment fetch is
        // this activity's only HTTPS user, and without init every
        // fetch fails with "trust not initialized" (danmaku silently
        // never appeared because of this).
        Net.init(this);
        // Keep the screen on while this player is up: unlike
        // PlayerActivity it never set the flag, so the display slept
        // mid-playback (the user's report). Paused counts too — the
        // user is still on the playback screen.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_ffplayer);
        videoPane = (FFVideoView) findViewById(R.id.ff_video);
        danmakuView = (DanmakuView) findViewById(R.id.ff_danmaku);
        status = (TextView) findViewById(R.id.ff_status);
        playPauseButton = (Button) findViewById(R.id.ff_playpause);
        playPauseButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { togglePause(); }
        });
        danmakuOn = Quality.loadDanmakuOn(this);
        danmakuButton = (Button) findViewById(R.id.ff_danmaku_toggle);
        danmakuButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setDanmakuOn(!danmakuOn); }
        });
        applyDanmakuOn(false);
        controlsBar = findViewById(R.id.ff_controls);
        final Button qualityButton = (Button) findViewById(R.id.ff_quality);
        qualityButton.setText(Quality.buttonLabel(Quality.load(this)));
        qualityButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                // Quality applies from the next playback (the running
                // stream is not switched mid-play); just persist it.
                int next = Quality.next(Quality.load(FFPlayerActivity.this));
                Quality.save(FFPlayerActivity.this, next);
                qualityButton.setText(Quality.buttonLabel(next));
                uiStatus("画質は次回から " + Quality.label(next)
                        + (next == Quality.AUTO
                            ? "(" + Quality.heightLabel(Quality.autoTargetHeight()) + ")" : ""));
            }
        });
        findViewById(R.id.ff_fullscreen).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setFullscreen(true); }
        });
        findViewById(R.id.ff_close).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { exitToDetail(); }
        });
        // In fullscreen the chrome is hidden; tapping the picture
        // brings it back. The danmaku view sits on top of the video
        // view, so it needs the listener too.
        View.OnClickListener tapExit = new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (fullscreen) setFullscreen(false);
            }
        };
        videoPane.setOnClickListener(tapExit);
        danmakuView.setOnClickListener(tapExit);
        danmakuView.setProvider(new DanmakuView.PositionProvider() {
            @Override public int positionMs() { return (int) currentPosMs; }
        });

        String path = getIntent().getStringExtra("file_path");
        if (path == null && getIntent().getData() != null) {
            // VIEW intent (file manager / adb): play the given file directly
            path = getIntent().getData().getPath();
        }
        videoId = getIntent().getStringExtra("video_id");
        final String marker = getIntent().getStringExtra("wait_marker");
        final String fpath = path;
        if (path == null || !(new File(path).exists())) {
            status.setText("ファイルがありません");
            return;
        }
        if (videoId != null) {
            danmakuStatus = "弾幕取得中";
            startCommentFetch(videoId);
        }
        final boolean light = Quality.lightEnabled(this);
        lightDecode = light;
        danmakuView.setLightMode(light);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    handle = FFPlayer.nativeOpen(fpath, marker, light ? 1 : 0);
                } catch (Throwable t) {
                    uiStatus("FFmpeg読み込み失敗: " + t);
                    return;
                }
                if (handle == 0) {
                    uiStatus("ファイルを開けませんでした");
                    return;
                }
                int[] info = FFPlayer.nativeInfo(handle);
                vWidth = info[0]; vHeight = info[1]; durationMs = info[2];
                audioRate = info[3]; hasAudio = info[6] == 1;
                if (info[5] != 1 || vWidth == 0) {
                    uiStatus("映像ストリームがありません");
                    return;
                }
                bitmap = Bitmap.createBitmap(vWidth, vHeight, Bitmap.Config.RGB_565);
                rgbBuffer = ByteBuffer.allocateDirect(vWidth * vHeight * 2);
                rgbBuffer.order(ByteOrder.nativeOrder());
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        videoPane.setBitmap(bitmap);
                        startPlayback();
                    }
                });
            }
        }).start();
    }

    private void startPlayback() {
        running = true;
        PlayClock.start();
        wallStart = System.currentTimeMillis();
        statWindowStart = wallStart;
        if (hasAudio && audioRate > 0) {
            int minBuf = AudioTrack.getMinBufferSize(audioRate,
                    AudioFormat.CHANNEL_CONFIGURATION_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            audioTrack = new AudioTrack(AudioManager.STREAM_MUSIC, audioRate,
                    AudioFormat.CHANNEL_CONFIGURATION_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf * 2, 16384), AudioTrack.MODE_STREAM);
            audioTrack.play();
            audioThread = new Thread(new Runnable() {
                @Override public void run() { audioLoop(); }
            }, "ff-audio");
            audioThread.start();
        }
        videoThread = new Thread(new Runnable() {
            @Override public void run() { videoLoop(); }
        }, "ff-video");
        videoThread.start();
        if (danmakuOn) danmakuView.start();
        uiStatus("FF再生開始 " + vWidth + "x" + vHeight
                + (hasAudio ? " / 音声 " + audioRate + "Hz" : " / 音声なし")
                + lightSuffix());
    }

    private void audioLoop() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        } catch (Exception ignored) {}
        byte[] buf = new byte[8192];
        while (running) {
            if (paused) { sleepQuiet(30); continue; }
            int n = FFPlayer.nativeReadAudio(handle, buf, buf.length);
            if (n > 0) {
                audioTrack.write(buf, 0, n);
            } else if (n == 0) {
                sleepQuiet(5);
            } else {
                break; // drained
            }
        }
    }

    private long audioClockMs() {
        long now = System.currentTimeMillis();
        long pausedNow = paused ? (now - pauseBegan) : 0;
        long wall = (now - wallStart - pausedTotal - pausedNow) + (firstPts < 0 ? 0 : firstPts);
        if (audioTrack == null) return wall;
        int head = audioTrack.getPlaybackHeadPosition();
        if (head < lastHead) headBase += (1L << 32);
        lastHead = head;
        long frames = headBase + head;
        long audio = frames * 1000L / audioRate + (firstPts < 0 ? 0 : firstPts);
        // A played-frame counter can never run ahead of real time. Some
        // HALs (notably emulator audio) return garbage head positions;
        // if the audio clock claims to be far in the future it would
        // make every video frame "late" and drop them all, so distrust
        // it and fall back to the wall clock.
        if (audio > wall + 1000) return wall;
        // The video follows the faster clock: if the audio head stalls
        // (e.g. an emulator with no audio device, or an underrun), the
        // wall clock keeps frames flowing instead of dropping them all.
        return Math.max(audio, wall);
    }

    private void videoLoop() {
        try {
            android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        } catch (Exception ignored) {}
        while (running) {
            if (paused) { sleepQuiet(30); continue; }
            long pts = FFPlayer.nativeNextFramePts(handle);
            if (pts == -2) {
                finished = true;
                uiStatus("再生終了 " + fmtTime(currentPosMs) + " / " + fmtTime(durationMs)
                        + " ・ 落ち " + framesDropped + "フレーム" + danmakuSuffix()
                        + lightSuffix());
                break;
            }
            if (pts == -1) { sleepQuiet(5); continue; }
            if (firstPts < 0) firstPts = pts;
            long clock = audioClockMs();
            long diff = pts - clock;
            if (diff < -2000) {
                // Hopelessly behind: the decoder is slower than realtime
                // (e.g. software decode on a slow CPU). Dropping frames
                // can never catch up because each dropped frame still
                // costs a full decode. Resync the clocks to this frame
                // instead and keep playing at the achievable rate.
                firstPts = pts;
                wallStart = System.currentTimeMillis();
                statWindowStart = wallStart;
                pausedTotal = 0;
                if (audioTrack != null) {
                    try {
                        audioTrack.pause();
                        audioTrack.flush();
                        audioTrack.play();
                    } catch (Exception ignored) {}
                    lastHead = 0;
                    headBase = 0;
                }
                clock = audioClockMs();
                diff = pts - clock;
            }
            if (diff < -150) {
                // too late: decode-and-discard to keep up
                FFPlayer.nativeCommitFrame(handle, rgbBuffer);
                framesDropped++;
                continue;
            }
            if (diff > 5) {
                sleepQuiet((int) Math.min(diff - 2, 50));
                continue; // re-check the same held frame
            }
            if (FFPlayer.nativeCommitFrame(handle, rgbBuffer)) {
                rgbBuffer.position(0);
                bitmap.copyPixelsFromBuffer(rgbBuffer);
                currentPosMs = pts;
                PlayClock.update(pts);
                framesDrawn++;
                statWindowFrames++;
                videoPane.postInvalidate();
                long now = System.currentTimeMillis();
                if (now - statWindowStart >= 2000) {
                    final int fps = (int) (statWindowFrames * 1000 / (now - statWindowStart));
                    statWindowStart = now;
                    statWindowFrames = 0;
                    final long pos = currentPosMs;
                    final int drop = framesDropped;
                    // For a growing file, durationMs is the estimate from
                    // open time and quickly falls behind the position;
                    // never show a total smaller than the position.
                    final long totalDisp = Math.max(durationMs, pos);
                    final String dmk = danmakuSuffix();
                    final String lg = lightSuffix();
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            status.setText("FF再生中 " + fmtTime(pos) + " / " + fmtTime(totalDisp)
                                    + " ・ " + fps + "fps ・ 落ち " + drop + dmk + lg);
                        }
                    });
                }
            }
        }
    }

    /** Fullscreen: landscape + system status bar hidden + chrome
     *  (status line and buttons) hidden, so the picture and the
     *  danmaku overlay get the whole screen. The activity already
     *  handles orientation via configChanges, and DanmakuView
     *  recomputes its lanes from the view size every frame, so the
     *  overlay follows the rotation on its own. */
    private void setFullscreen(boolean on) {
        fullscreen = on;
        if (on) {
            getWindow().addFlags(
                android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN);
            setRequestedOrientation(
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
            status.setVisibility(View.GONE);
            if (controlsBar != null) controlsBar.setVisibility(View.GONE);
        } else {
            getWindow().clearFlags(
                android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN);
            setRequestedOrientation(
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
            status.setVisibility(View.VISIBLE);
            if (controlsBar != null) controlsBar.setVisibility(View.VISIBLE);
        }
    }

    /** Leaving playback returns to the video's detail screen,
     *  skipping PlayerActivity (the download screen). PlayerActivity
     *  hosts the download engine, so it stays alive while this
     *  player runs — but it is not a screen the user should land
     *  on. CLEAR_TOP finishes it on the way out, which also stops
     *  the download (its onDestroy cancels the engine). When this
     *  player was opened directly (file manager / VIEW intent)
     *  there is no detail screen, so just finish. */
    private void exitToDetail() {
        if (videoId != null) {
            Intent it = new Intent(this, DetailActivity.class);
            it.putExtra("id", videoId);
            it.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(it);
        }
        finish();
    }

    @Override public void onBackPressed() {
        if (fullscreen) {
            setFullscreen(false);
            return;
        }
        exitToDetail();
    }

    private void togglePause() {
        if (finished) return;
        paused = !paused;
        if (audioTrack != null) {
            if (paused) audioTrack.pause(); else audioTrack.play();
        } else {
            long now = System.currentTimeMillis();
            if (paused) pauseBegan = now; else pausedTotal += now - pauseBegan;
        }
        playPauseButton.setText(getString(paused ? R.string.play : R.string.pause));
        // danmaku follows the position provider, which freezes while paused
    }

    /** The danmaku switch: OFF hides the overlay and stops its tick
     *  (no drawing cost at all), ON brings it back. Persisted, and
     *  shared with PlayerActivity's switch via the same pref. */
    private void setDanmakuOn(boolean on) {
        danmakuOn = on;
        Quality.saveDanmakuOn(this, on);
        applyDanmakuOn(true);
    }

    private void applyDanmakuOn(boolean allowStart) {
        if (danmakuButton != null) {
            danmakuButton.setText(getString(danmakuOn
                    ? R.string.danmaku_on : R.string.danmaku_off));
        }
        if (danmakuView == null) return;
        if (danmakuOn) {
            danmakuView.setVisibility(View.VISIBLE);
            if (allowStart && running && danmakuView.hasComments()) danmakuView.start();
        } else {
            danmakuView.stop();
            danmakuView.setVisibility(View.GONE);
        }
    }

    private volatile boolean commentFetchAlive = true;

    private String danmakuSuffix() {
        String s = danmakuStatus;
        return (s == null || s.length() == 0) ? "" : " ・ " + s;
    }

    private String lightSuffix() {
        return lightDecode ? " ・ 軽量" : "";
    }

    private void applyComments(final ArrayList<Danmaku.Comment> list) {
        android.util.Log.i("nicoics-dmk", "comments applied: " + list.size());
        danmakuStatus = "弾幕 " + list.size() + "件";
        runOnUiThread(new Runnable() {
            @Override public void run() {
                danmakuView.setComments(list);
                if (danmakuOn) danmakuView.start();
            }
        });
    }

    // Menu item ids are offset per group (quality 100+mode, danmaku
    // 200, light 300+mode). The old quality ids were the raw modes,
    // so AUTO was item id 0 — Menu.NONE, a value the framework
    // treats specially. The danmaku entry is deliberately NOT
    // checkable: on Android 2.1 the options menu overflows into an
    // expanded "More" list whose checked-state handling is visibly
    // unreliable (radio marks desync from the saved values), so the
    // switch state lives only in the pref + this field, and the
    // item title shows it ("弾幕:ON/OFF"). Nothing in the menu
    // machinery can then flip danmaku_on as a side effect of the
    // user picking a quality or light-mode item.
    private String danmakuMenuTitle() {
        return getString(R.string.danmaku_label) + ":" + (danmakuOn ? "ON" : "OFF");
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        int cur = Quality.load(this);
        for (int mode : Quality.ORDER) {
            MenuItem it = menu.add(1, 100 + mode, mode, "画質:" + Quality.label(mode));
            it.setChecked(mode == cur);
        }
        menu.setGroupCheckable(1, true, true);
        menu.add(2, 200, 100, danmakuMenuTitle());
        int lcur = Quality.loadLightMode(this);
        for (int lm : Quality.LIGHT_ORDER) {
            MenuItem it = menu.add(3, 300 + lm, 200 + lm,
                    "軽量化:" + Quality.lightLabel(lm));
            it.setChecked(lm == lcur);
        }
        menu.setGroupCheckable(3, true, true);
        return true;
    }

    @Override
    public boolean onPrepareOptionsMenu(Menu menu) {
        int cur = Quality.load(this);
        int lcur = Quality.loadLightMode(this);
        for (int i = 0; i < menu.size(); i++) {
            MenuItem it = menu.getItem(i);
            if (it.getGroupId() == 1) it.setChecked(it.getItemId() == 100 + cur);
            if (it.getGroupId() == 2) it.setTitle(danmakuMenuTitle());
            if (it.getGroupId() == 3) it.setChecked(it.getItemId() == 300 + lcur);
        }
        return super.onPrepareOptionsMenu(menu);
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getGroupId() == 3) {
            // Light decode is an open-time decoder setting, so like
            // quality it applies from the next playback.
            int lm = item.getItemId() - 300;
            Quality.saveLightMode(this, lm);
            uiStatus("軽量化は次回から " + Quality.lightLabel(lm)
                    + (lm == Quality.LIGHT_AUTO
                        ? "(自動判定は現在 " + (Quality.autoLightOn() ? "ON" : "OFF") + ")" : ""));
            return true;
        }
        if (item.getGroupId() == 2) {
            setDanmakuOn(!danmakuOn);
            return true;
        }
        if (item.getGroupId() == 1) {
            // Applies from the next playback; the running stream stays.
            int mode = item.getItemId() - 100;
            Quality.save(this, mode);
            View b = findViewById(R.id.ff_quality);
            if (b instanceof Button) ((Button) b).setText(Quality.buttonLabel(mode));
            uiStatus("画質は次回から " + Quality.label(mode));
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void startCommentFetch(final String id) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    android.os.Process.setThreadPriority(
                            android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Exception ignored) {}
                // PlayerActivity fetches comments in parallel for its
                // own overlay (it starts earlier, at normal priority,
                // and honours the user's boost setting) and publishes
                // them to DanmakuCache. Keep polling that cache for as
                // long as this player is alive — the old 30 s cutoff
                // lost the danmaku whenever PlayerActivity's fetch was
                // slow or had to retry. If nothing has arrived after
                // 15 s, fetch it ourselves; on failure wait 10 s and
                // retry (max 6 attempts), still watching the cache.
                long startedAt = System.currentTimeMillis();
                int attempts = 0;
                Exception last = null;
                while (commentFetchAlive) {
                    ArrayList<Danmaku.Comment> cached = DanmakuCache.get(id);
                    if (cached != null) {
                        applyComments(cached);
                        return;
                    }
                    long elapsed = System.currentTimeMillis() - startedAt;
                    if (elapsed >= 15000 && attempts < 6) {
                        attempts++;
                        danmakuStatus = "弾幕取得中(自前 " + attempts + "回目)";
                        try {
                            WatchApi.NvInfo nv = WatchApi.fetchNvComment(id);
                            if (nv == null) throw new IOException("nv info null");
                            Danmaku.Result res = Danmaku.fetchEx(nv, 0, null);
                            DanmakuCache.put(id, res.list);
                            applyComments(res.list);
                            return;
                        } catch (Exception e) {
                            last = e;
                            android.util.Log.e("nicoics-dmk",
                                    "comment fetch failed (FF, attempt " + attempts + ")", e);
                            danmakuStatus = "弾幕失敗: " + e.getMessage();
                            // Wait 10 s before the next attempt, still
                            // polling the cache every second.
                            for (int w = 0; w < 10 && commentFetchAlive; w++) {
                                ArrayList<Danmaku.Comment> c2 = DanmakuCache.get(id);
                                if (c2 != null) {
                                    applyComments(c2);
                                    return;
                                }
                                try {
                                    Thread.sleep(1000);
                                } catch (InterruptedException ie) {
                                    return;
                                }
                            }
                            continue;
                        }
                    }
                    if (attempts >= 6) {
                        // Final failure stays in danmakuStatus, so the
                        // periodic status line keeps showing it.
                        if (last != null) {
                            danmakuStatus = "弾幕失敗: " + last.getMessage();
                        }
                        return;
                    }
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }).start();
    }

    private void uiStatus(final String text) {
        runOnUiThread(new Runnable() {
            @Override public void run() { status.setText(text); }
        });
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    private static String fmtTime(long ms) {
        if (ms < 0) return "--:--";
        long s = ms / 1000;
        return (s / 60) + ":" + (s % 60 < 10 ? "0" : "") + (s % 60);
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        running = false;
        commentFetchAlive = false;
        PlayClock.stop();
        try { if (audioThread != null) audioThread.join(500); } catch (Exception ignored) {}
        try { if (videoThread != null) videoThread.join(500); } catch (Exception ignored) {}
        if (audioTrack != null) {
            try { audioTrack.stop(); } catch (Exception ignored) {}
            audioTrack.release();
            audioTrack = null;
        }
        danmakuView.stop();
        if (handle != 0) {
            FFPlayer.nativeClose(handle);
            handle = 0;
        }
    }
}

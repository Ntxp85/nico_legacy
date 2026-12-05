package com.xp.nicoics;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.MediaController;
import android.widget.TextView;
import android.widget.VideoView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

public class PlayerActivity extends Activity {

    private TextView status;
    private VideoView videoView;
    private DanmakuView danmakuView;
    private Button danmakuButton;
    private Button boostButton;
    // Comment boost = how many 1000-comment history pages to fetch per thread
    // (the comment-zouryou mechanism). 0 = the standard set only.
    private static final int[] PAGE_LEVELS = {0, 3, 6, 10, 30};
    /** Boost button labels, loaded from string resources in onCreate. */
    private String[] pageLabels;
    private int pageIndex = 0;
    private int commentGen = 0;
    private boolean danmakuOn = true;
    private Button fileButton;
    private Button ffButton;
    private boolean useFF = false;      // 2.x: stream TS into the FFmpeg player
    private boolean ffLaunched = false;
    private java.io.File growingMarker; // exists while the engine is downloading
    private Button fsButton;
    private View bottomBar;
    private PlayerEngine engine;
    private StreamServer server;
    private String videoId;
    private Button qualityButton;
    /** User's saved quality mode (Quality.*). */
    private int qualityMode = Quality.AUTO;
    /** Stock-player auto-retry drops this session only to LOWEST. */
    private boolean sessionLowest = false;
    /** Android 2.x (API < 11): the media framework has no MPEG-TS demuxer,
     *  so the engine writes an MP4 and playback starts from the file once
     *  the download completes, instead of the TS live stream. */
    private boolean mp4Mode = false;
    private boolean autoRetried = false;
    private boolean playbackStarted = false;
    private boolean fullscreen = false;
    private final Handler uiHandler = new Handler();
    private final Runnable hideFsButton = new Runnable() {
        @Override public void run() {
            if (fullscreen && fsButton != null) fsButton.setVisibility(View.GONE);
        }
    };
    // YouTube-style double-tap seek (-10s on the left half, +10s on the right;
    // repeated double-taps on the same side accumulate in 10s steps).
    private GestureDetector gestureDetector;
    private TextView seekBackIndicator;
    private TextView seekFwdIndicator;
    private int seekBasePos = -1;
    private int seekAccumMs = 0;
    private int seekSide = 0;
    private long lastSeekTapMs = 0;
    private final Runnable hideSeekIndicators = new Runnable() {
        @Override public void run() {
            if (seekBackIndicator != null) seekBackIndicator.setVisibility(View.GONE);
            if (seekFwdIndicator != null) seekFwdIndicator.setVisibility(View.GONE);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Lang.apply(this);
        setContentView(R.layout.activity_player);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Net.init(this);

        status = (TextView) findViewById(R.id.player_status);
        videoView = (VideoView) findViewById(R.id.video_view);
        danmakuView = (DanmakuView) findViewById(R.id.danmaku_view);
        danmakuView.setLightMode(Quality.lightEnabled(this));
        danmakuView.setProvider(new DanmakuView.PositionProvider() {
            @Override public int positionMs() {
                try {
                    return videoView.getCurrentPosition();
                } catch (Exception e) {
                    return 0;
                }
            }
        });
        pageLabels = new String[]{
                getString(R.string.boost_standard), getString(R.string.boost_3),
                getString(R.string.boost_6), getString(R.string.boost_10),
                getString(R.string.boost_max)};
        // The danmaku switch is shared with the FF player through
        // the "nico_legacy" prefs: start from the saved value.
        danmakuOn = Quality.loadDanmakuOn(this);
        danmakuButton = (Button) findViewById(R.id.danmaku_button);
        applyDanmakuOn();
        danmakuButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                danmakuOn = !danmakuOn;
                Quality.saveDanmakuOn(PlayerActivity.this, danmakuOn);
                applyDanmakuOn();
            }
        });
        boostButton = (Button) findViewById(R.id.boost_button);
        boostButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                pageIndex = (pageIndex + 1) % PAGE_LEVELS.length;
                boostButton.setText(pageLabels[pageIndex]);
                startCommentFetch();
            }
        });
        qualityMode = Quality.load(this);
        qualityButton = (Button) findViewById(R.id.quality_button);
        refreshQualityButton();
        qualityButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                // Cycle to the next mode, persist it, and restart the
                // engine so the new quality is fetched (its own cache
                // file, so switching back is instant).
                setQualityMode(Quality.next(qualityMode), true);
            }
        });
        fileButton = (Button) findViewById(R.id.file_play_button);
        fsButton = (Button) findViewById(R.id.fullscreen_button);
        bottomBar = findViewById(R.id.player_bottom_bar);
        videoView.setMediaController(new MediaController(this));
        fsButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setFullscreen(!fullscreen); }
        });
        seekBackIndicator = (TextView) findViewById(R.id.seek_back_indicator);
        seekFwdIndicator = (TextView) findViewById(R.id.seek_fwd_indicator);
        gestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDoubleTap(MotionEvent e) {
                doSeekGesture(e.getX() < videoView.getWidth() / 2 ? -1 : 1);
                return false;
            }
        });
        videoView.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent event) {
                if (fullscreen && event.getAction() == MotionEvent.ACTION_DOWN) {
                    if (fsButton.getVisibility() == View.VISIBLE) {
                        fsButton.setVisibility(View.GONE);
                        uiHandler.removeCallbacks(hideFsButton);
                    } else {
                        fsButton.setVisibility(View.VISIBLE);
                        uiHandler.removeCallbacks(hideFsButton);
                        uiHandler.postDelayed(hideFsButton, 3500);
                    }
                }
                gestureDetector.onTouchEvent(event);
                return false; // let VideoView/MediaController handle it too
            }
        });

        try {
            mp4Mode = Integer.parseInt(android.os.Build.VERSION.SDK) < 11;
        } catch (Exception ignored) {}
        // 2.x no longer waits for the full download + MP4 remux (far too
        // slow): the engine writes TS progressively and the FFmpeg
        // software player tail-follows it from the first segments.
        useFF = mp4Mode;

        // Quality is no longer forced to the lightest stream on 2.x:
        // the FFmpeg player decodes in software, so the user's quality
        // mode (default AUTO -> 360p on an IS03-class device) rules.
        // Only the stock player's error retry still drops to LOWEST,
        // for that session only (see the OnErrorListener below).

        videoId = getIntent().getStringExtra("video_id");
        // No setTitle(): the player activity uses a NoTitleBar theme so that
        // fullscreen is really fullscreen (a title bar stayed visible before).
        if (videoId == null) {
            status.setText("動画IDがありません");
            return;
        }

        startCommentFetch();

        fileButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { playFile(); }
        });
        ffButton = (Button) findViewById(R.id.ff_play_button);
        if (mp4Mode) ffButton.setVisibility(View.VISIBLE);
        ffButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { launchFF(); }
        });
        videoView.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                if (!autoRetried) {
                    // One automatic retry with the lightest stream: the usual
                    // cause is a variant the old hardware decoder cannot take.
                    // Session-only: the saved quality mode is untouched.
                    autoRetried = true;
                    sessionLowest = true;
                    refreshQualityButton();
                    uiStatus("プレイヤーエラー (what=" + what + ", extra=" + extra
                            + ")。最低画質で再試行します…");
                    try { videoView.stopPlayback(); } catch (Exception ignored) {}
                    startEngineAndServer();
                    return true;
                }
                String summary = (engine != null && engine.streamSummary != null
                        && engine.streamSummary.length() > 0)
                        ? engine.streamSummary : videoId;
                uiStatus("プレイヤーエラー (what=" + what + ", extra=" + extra + ")。"
                        + ((engine != null && engine.isComplete()) ? "「ファイル再生」を試してください" : "ダウンロード完了後に「ファイル再生」を試してください")
                        + " [" + summary + "]");
                exportTsFiles();
                return true;
            }
        });

        startEngineAndServer();
    }

    /** Copy the converted TS files to external storage so a failing title's
     *  exact bytes can be pulled off the device (USB/adb) for analysis. */
    private void exportTsFiles() {
        final File cache = getCacheDir();
        final String id = videoId;
        new Thread(new Runnable() {
            @Override public void run() {
                File sd = android.os.Environment.getExternalStorageDirectory();
                if (sd == null) return;
                int copied = 0;
                String[] suffixes = {"", "_low", "_qauto", "_q720", "_q480", "_q360", "_q240"};
                String[] exts = {".ts", ".mp4"};
                for (String sfx : suffixes) {
                  for (String ext : exts) {
                    File src = new File(cache, "play_" + id + sfx + ext);
                    if (!src.exists() || src.length() == 0) continue;
                    File dst = new File(sd, "NicoLegacy_" + id + sfx + ext);
                    try {
                        InputStream in = new FileInputStream(src);
                        OutputStream out = new FileOutputStream(dst);
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        out.close();
                        in.close();
                        copied++;
                    } catch (Exception ignored) {}
                  }
                }
                if (copied > 0) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            status.setText(status.getText()
                                    + "\n診断用に変換済みファイルを /sdcard/NicoLegacy_" + id + ".* へ保存しました");
                        }
                    });
                }
            }
        }).start();
    }

    /** Double-tap seek: -10s on the left half, +10s on the right half.
     *  Chained double-taps on the same side accumulate (20s, 30s, ...). */
    private void doSeekGesture(int side) {
        int dur;
        try {
            dur = videoView.getDuration();
        } catch (Exception e) {
            return;
        }
        if (dur <= 0) return;
        long now = System.currentTimeMillis();
        if (side != seekSide || now - lastSeekTapMs > 900 || seekBasePos < 0) {
            try {
                seekBasePos = videoView.getCurrentPosition();
            } catch (Exception e) {
                return;
            }
            seekAccumMs = 0;
            seekSide = side;
        }
        seekAccumMs += side * 10000;
        lastSeekTapMs = now;
        int target = seekBasePos + seekAccumMs;
        if (target < 0) target = 0;
        if (target > dur) target = dur;
        try {
            videoView.seekTo(target);
        } catch (Exception ignored) {}
        TextView ind = (side < 0) ? seekBackIndicator : seekFwdIndicator;
        TextView other = (side < 0) ? seekFwdIndicator : seekBackIndicator;
        if (other != null) other.setVisibility(View.GONE);
        if (ind != null) {
            int secs = Math.abs(seekAccumMs) / 1000;
            ind.setText(side < 0 ? ("◀◀ " + secs + "秒") : (secs + "秒 ▶▶"));
            ind.setVisibility(View.VISIBLE);
        }
        uiHandler.removeCallbacks(hideSeekIndicators);
        uiHandler.postDelayed(hideSeekIndicators, 700);
        if (fullscreen) {
            // A seek gesture is a video interaction: keep the chrome hidden.
            fsButton.setVisibility(View.GONE);
            uiHandler.removeCallbacks(hideFsButton);
        }
    }

    /** (Re)creates the engine + stream server for the current quality mode. */
    private void startEngineAndServer() {
        if (server != null) {
            server.stop();
            server = null;
        }
        if (engine != null) engine.cancel();
        playbackStarted = false;
        deleteGrowingMarker();
        // FF streaming on 2.x needs the progressive TS, not the MP4 remux.
        engine = new PlayerEngine(getCacheDir(), videoId, effectiveQualityMode(),
                useFF ? false : mp4Mode);

        if (engine.isComplete()) {
            status.setText("キャッシュ済みです (" + Quality.label(effectiveQualityMode()) + ")");
            fileButton.setEnabled(true);
            if (ffButton != null) ffButton.setEnabled(true);
            if (useFF) {
                ffLaunched = true;
                launchFF();
            } else {
                playFile();
            }
            return;
        }
        if (useFF) {
            ffLaunched = false;
            growingMarker = new java.io.File(engine.getTsFile().getAbsolutePath() + ".growing");
            try { growingMarker.createNewFile(); } catch (Exception ignored) {}
        }

        try {
            final int port;
            if (mp4Mode) {
                // No live stream on 2.x: the MP4 gets its moov box only at
                // the end, so playback starts from onDone via playFile().
                server = null;
                port = -1;
            } else {
                server = new StreamServer(engine.getTsFile(), engine);
                port = server.start();
            }
            engine.start(new PlayerEngine.Listener() {
                @Override public void onStatus(final String text) { uiStatus(text); }
                @Override public void onReady() {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (useFF) {
                                // First segments are on disk: start the FF
                                // player now; it tail-follows the growing TS
                                // while the download continues behind it.
                                if (!ffLaunched) {
                                    ffLaunched = true;
                                    uiStatus("FF再生を開始します（ダウンロード継続中）");
                                    launchFF();
                                }
                                return;
                            }
                            if (mp4Mode) return; // 2.x: playback starts at onDone
                            if (!playbackStarted) {
                                playbackStarted = true;
                                videoView.setVideoURI(Uri.parse("http://127.0.0.1:" + port + "/stream.ts"));
                                videoView.requestFocus();
                                videoView.start();
                            }
                        }
                    });
                }
                @Override public void onDone(File tsFile) {
                    deleteGrowingMarker();
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            fileButton.setEnabled(true);
            if (ffButton != null) ffButton.setEnabled(true);
                            if (useFF) {
                                uiStatus("ダウンロード完了");
                            } else if (mp4Mode) {
                                playFile();
                            } else {
                                uiStatus("ダウンロード完了。このまま続けて再生できます。切り替える場合は「ファイル再生」");
                            }
                        }
                    });
                }
                @Override public void onError(final String message) {
                    deleteGrowingMarker();
                    uiStatus("失敗: " + message);
                }
            });
        } catch (Exception e) {
            status.setText("起動失敗: " + e.getMessage());
        }
    }

    private int effectiveQualityMode() {
        return sessionLowest ? Quality.LOWEST : qualityMode;
    }

    private void refreshQualityButton() {
        if (qualityButton == null) return;
        qualityButton.setText(sessionLowest ? "画質:最低(再試行)"
                : Quality.buttonLabel(qualityMode));
    }

    /** Persist a new quality mode and (optionally) restart the engine
     *  so it takes effect. An explicit user choice also clears the
     *  stock-player retry's session-only LOWEST override. */
    private void setQualityMode(int mode, boolean restart) {
        qualityMode = mode;
        sessionLowest = false;
        Quality.save(this, mode);
        refreshQualityButton();
        if (restart && videoId != null) startEngineAndServer();
    }

    // Same menu-id scheme as FFPlayerActivity (see the comment
    // there): quality items are 100+mode (never item id 0 =
    // Menu.NONE), and the danmaku entry is a plain, non-checkable
    // item whose title shows the switch state, so the Android 2.1
    // expanded menu's checked-state machinery cannot corrupt the
    // shared danmaku_on pref.
    private String danmakuMenuTitle() {
        return getString(R.string.danmaku_label) + ":" + (danmakuOn ? "ON" : "OFF");
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        for (int mode : Quality.ORDER) {
            MenuItem it = menu.add(1, 100 + mode, mode, "画質:" + Quality.label(mode));
            it.setChecked(mode == qualityMode);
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
        int lcur = Quality.loadLightMode(this);
        for (int i = 0; i < menu.size(); i++) {
            MenuItem it = menu.getItem(i);
            if (it.getGroupId() == 1) it.setChecked(it.getItemId() == 100 + qualityMode);
            if (it.getGroupId() == 2) it.setTitle(danmakuMenuTitle());
            if (it.getGroupId() == 3) it.setChecked(it.getItemId() == 300 + lcur);
        }
        return super.onPrepareOptionsMenu(menu);
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getGroupId() == 3) {
            // Light decode is read by FFPlayerActivity at open time,
            // so saving it here is all that is needed.
            int lm = item.getItemId() - 300;
            Quality.saveLightMode(this, lm);
            uiStatus("軽量化は次回再生から " + Quality.lightLabel(lm)
                    + (lm == Quality.LIGHT_AUTO
                        ? "(自動判定は現在 " + (Quality.autoLightOn() ? "ON" : "OFF") + ")" : ""));
            return true;
        }
        if (item.getGroupId() == 2) {
            danmakuOn = !danmakuOn;
            Quality.saveDanmakuOn(this, danmakuOn);
            applyDanmakuOn();
            return true;
        }
        if (item.getGroupId() == 1) {
            setQualityMode(item.getItemId() - 100, true);
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    /** Fetch comments in the background and hand them to the danmaku overlay. */
    private void startCommentFetch() {
        startCommentFetch(0);
    }

    private void startCommentFetch(final int attempt) {
        final String id = videoId;
        final int pages = PAGE_LEVELS[pageIndex];
        final int gen = ++commentGen;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    WatchApi.NvInfo nv = WatchApi.fetchNvComment(id);
                    if (nv == null) throw new java.io.IOException("nv info null");
                    final Danmaku.Result res = Danmaku.fetchEx(nv, pages, new Danmaku.Progress() {
                        @Override public void onProgress(final int total) {
                            if (pages <= 0 || gen != commentGen) return;
                            runOnUiThread(new Runnable() {
                                @Override public void run() {
                                    uiStatus("コメント増量取得中… " + total + "件");
                                }
                            });
                        }
                    });
                    // Publish to the shared cache right here on the
                    // background thread: the FF player polls this cache,
                    // and waiting for the UI thread only adds delay (and
                    // a lost race if this activity is busy).
                    DanmakuCache.put(id, res.list);
                    android.util.Log.i("nicoics-dmk",
                            "comments fetched (PlayerActivity): " + res.list.size());
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (gen != commentGen) return; // superseded by a newer fetch
                            danmakuView.setComments(res.list);
                            if (danmakuOn) danmakuView.start();
                            if (pages > 0) {
                                if (res.loginRequired) {
                                    uiStatus("増量にはログインが必要です（ゲストでは過去ログ不可）。コメント "
                                            + res.list.size() + "件を表示");
                                } else {
                                    uiStatus("コメント " + res.list.size() + "件（全 "
                                            + res.totalAvailable + "件中）");
                                }
                            }
                        }
                    });
                } catch (Exception e) {
                    // Do not swallow: log it, and retry once after 5 s.
                    // A silent failure here starves the FF player's
                    // danmaku too, because it waits on the shared cache.
                    android.util.Log.e("nicoics-dmk",
                            "comment fetch failed (PlayerActivity)", e);
                    if (attempt == 0) {
                        try { Thread.sleep(5000); } catch (InterruptedException ie) { return; }
                        if (gen == commentGen) startCommentFetch(1);
                    }
                }
            }
        }).start();
    }

    /** Reflect danmakuOn in the button, the overlay visibility and
     *  its tick. The caller persists the value (Quality.saveDanmakuOn). */
    private void applyDanmakuOn() {
        if (danmakuButton != null) {
            danmakuButton.setText(getString(danmakuOn
                    ? R.string.danmaku_on : R.string.danmaku_off));
        }
        if (danmakuView == null) return;
        danmakuView.setVisibility(danmakuOn ? View.VISIBLE : View.GONE);
        if (danmakuOn) {
            if (danmakuView.hasComments()) danmakuView.start();
        } else {
            danmakuView.stop();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // The FF player may have flipped the shared switch meanwhile.
        boolean saved = Quality.loadDanmakuOn(this);
        if (saved != danmakuOn) {
            danmakuOn = saved;
            applyDanmakuOn();
            return;
        }
        if (danmakuOn && danmakuView != null && danmakuView.hasComments()) danmakuView.start();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (danmakuView != null) danmakuView.stop();
    }

    /** Fullscreen (大画面): hide window chrome and control bars; video fills the screen. */
    public void setFullscreen(boolean on) {
        fullscreen = on;
        if (on) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        }
        status.setVisibility(on ? View.GONE : View.VISIBLE);
        bottomBar.setVisibility(on ? View.GONE : View.VISIBLE);
        fsButton.setText(getString(on ? R.string.fullscreen_exit : R.string.fullscreen));
        fsButton.setVisibility(View.VISIBLE);
        uiHandler.removeCallbacks(hideFsButton);
        if (on) uiHandler.postDelayed(hideFsButton, 3500); // auto-hide the exit button too
        setSystemUiVisibility(on);
        videoView.requestFocus();
    }

    /** Hide navigation/status UI on API 11+ via reflection (keeps API 3 safe). */
    private void setSystemUiVisibility(boolean fullscreenOn) {
        try {
            View decor = getWindow().getDecorView();
            java.lang.reflect.Method m = decor.getClass().getMethod("setSystemUiVisibility", int.class);
            // SYSTEM_UI_FLAG_LOW_PROFILE(1) | HIDE_NAVIGATION(2) | FULLSCREEN(4)
            m.invoke(decor, Integer.valueOf(fullscreenOn ? (1 | 2 | 4) : 0));
        } catch (Exception ignored) {}
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) setFullscreen(true);
        else if (newConfig.orientation == Configuration.ORIENTATION_PORTRAIT) setFullscreen(false);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && fullscreen) {
            setFullscreen(false);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    /** Opens the FFmpeg software player on the engine's TS file. While the
     *  growing marker exists the player waits at EOF instead of ending. */
    private void launchFF() {
        if (engine == null) return;
        java.io.File f = engine.getTsFile();
        if (!f.exists()) return;
        Intent it = new Intent(PlayerActivity.this, FFPlayerActivity.class);
        it.putExtra("file_path", f.getAbsolutePath());
        it.putExtra("video_id", videoId);
        if (growingMarker != null && growingMarker.exists()) {
            it.putExtra("wait_marker", growingMarker.getAbsolutePath());
        }
        startActivity(it);
    }

    private void deleteGrowingMarker() {
        if (growingMarker != null) {
            try { growingMarker.delete(); } catch (Exception ignored) {}
            growingMarker = null;
        }
    }

    private void playFile() {
        if (useFF) { launchFF(); return; }
        File f = engine.getTsFile();
        if (f.exists()) {
            // mediaserver runs as user "media" and opens the path itself:
            // an app-private 0600 file fails setDataSource with
            // PVMFErrNotSupported (1,-4) even though the file is valid.
            // Proven on the 2.1 emulator: the identical file plays after
            // chmod 644, and fails again as 0600. File.setReadable is
            // API 9+, so use the toolbox chmod binary (API 7-safe).
            // Done here, not only in the muxer: every MP4 playback --
            // fresh download, cached file, error-retry -- goes through
            // this method, including files written by older builds.
            try {
                Process p = Runtime.getRuntime().exec(
                        new String[]{"chmod", "644", f.getAbsolutePath()});
                p.waitFor();
            } catch (Exception ignored) {}
            playbackStarted = true;
            videoView.setVideoPath(f.getAbsolutePath());
            videoView.requestFocus();
            videoView.start();
            uiStatus("ファイルから再生中: " + f.getName());
        }
    }

    private void uiStatus(final String text) {
        runOnUiThread(new Runnable() {
            @Override public void run() { status.setText(text); }
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (server != null) server.stop();
        if (engine != null && !engine.isComplete()) engine.cancel();
        deleteGrowingMarker();
    }
}

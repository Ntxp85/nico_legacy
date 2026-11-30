package com.xp.nicoics;

import android.app.Activity;
import android.content.res.Configuration;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.view.GestureDetector;
import android.view.KeyEvent;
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
import java.lang.reflect.Method;

public class PlayerActivity extends Activity {

    private TextView status;
    private VideoView videoView;
    private DanmakuView danmakuView;
    private Button danmakuButton;
    private Button boostButton;
    // Comment boost = how many 1000-comment history pages to fetch per thread
    // (the comment-zouryou mechanism). 0 = the standard set only.
    private static final int[] PAGE_LEVELS = {0, 3, 6, 10, 30};
    private int pageIndex = 0;
    private String[] boostLabels;
    private int commentGen = 0;
    private boolean danmakuOn = true;
    private Button fileButton;
    private Button fsButton;
    private View bottomBar;
    private PlayerEngine engine;
    private StreamServer server;
    private String videoId;
    private boolean lowMode = false;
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
        setContentView(R.layout.activity_player);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Net.init(this);

        status = (TextView) findViewById(R.id.player_status);
        videoView = (VideoView) findViewById(R.id.video_view);
        danmakuView = (DanmakuView) findViewById(R.id.danmaku_view);
        danmakuView.setVideoView(videoView);
        danmakuView.setProvider(new DanmakuView.PositionProvider() {
            @Override public int positionMs() {
                try {
                    return videoView.getCurrentPosition();
                } catch (Exception e) {
                    return 0;
                }
            }
        });
        danmakuButton = (Button) findViewById(R.id.danmaku_button);
        danmakuButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                danmakuOn = !danmakuOn;
                danmakuButton.setText(danmakuOn ? R.string.danmaku_on : R.string.danmaku_off);
                danmakuView.setVisibility(danmakuOn ? View.VISIBLE : View.GONE);
                if (danmakuOn) danmakuView.start(); else danmakuView.stop();
            }
        });
        boostLabels = Res.array(R.array.comment_boost_labels);
        boostButton = (Button) findViewById(R.id.boost_button);
        boostButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                pageIndex = (pageIndex + 1) % PAGE_LEVELS.length;
                setBoostLabel();
                startCommentFetch();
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

        videoId = getIntent().getStringExtra("video_id");
        // No setTitle(): the player activity uses a NoTitleBar theme so that
        // fullscreen is really fullscreen (a title bar stayed visible before).
        if (videoId == null) {
            status.setText(R.string.player_no_video_id);
            return;
        }

        startCommentFetch();

        fileButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { playFile(); }
        });
        videoView.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                if (!autoRetried) {
                    // One automatic retry with the lightest stream: the usual
                    // cause is a variant the old hardware decoder cannot take.
                    autoRetried = true;
                    lowMode = true;
                    uiStatus(getString(R.string.player_error_retrying, what, extra));
                    try { videoView.stopPlayback(); } catch (Exception ignored) {}
                    startEngineAndServer();
                    return true;
                }
                String summary = (engine != null && engine.streamSummary != null
                        && !engine.streamSummary.isEmpty())
                        ? engine.streamSummary : videoId;
                uiStatus(getString(R.string.player_error, what, extra,
                        getString((engine != null && engine.isComplete())
                                ? R.string.player_error_try_file
                                : R.string.player_error_wait_file),
                        summary));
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
                String[] suffixes = {"", "_low"};
                for (String sfx : suffixes) {
                    File src = new File(cache, "play_" + id + sfx + ".ts");
                    if (!src.exists() || src.length() == 0) continue;
                    File dst = new File(sd, "NicoLegacy_" + id + sfx + ".ts");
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
                if (copied > 0) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            status.setText(status.getText() + "\n"
                                    + getString(R.string.player_ts_exported, id));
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
        } catch (Exception ignored) {
            return;
        }
        if (dur <= 0) return;
        long now = System.currentTimeMillis();
        if (side != seekSide || now - lastSeekTapMs > 900 || seekBasePos < 0) {
            try {
                seekBasePos = videoView.getCurrentPosition();
            } catch (Exception ignored) {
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
            ind.setText(getString(side < 0
                    ? R.string.seek_back_seconds
                    : R.string.seek_forward_seconds, secs));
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
        engine = new PlayerEngine(getCacheDir(), videoId, lowMode);

        if (engine.isComplete()) {
            status.setText(lowMode ? R.string.player_status_cached_low : R.string.player_status_cached);
            fileButton.setEnabled(true);
            playFile();
            return;
        }

        try {
            server = new StreamServer(engine.getTsFile(), engine);
            final int port = server.start();
            engine.start(new PlayerEngine.Listener() {
                @Override public void onStatus(final String text) { uiStatus(text); }
                @Override public void onReady() {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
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
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            fileButton.setEnabled(true);
                            uiStatus(getString(R.string.player_status_done));
                        }
                    });
                }
                @Override public void onError(final String message) {
                    uiStatus(getString(R.string.player_status_failed, message));
                }
            });
        } catch (Exception e) {
            status.setText(getString(R.string.player_status_start_failed,
                    String.valueOf(e.getMessage())));
        }
    }

    /** Fetch comments in the background and hand them to the danmaku overlay. */
    private void startCommentFetch() {
        final String id = videoId;
        final int pages = PAGE_LEVELS[pageIndex];
        final int gen = ++commentGen;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    WatchApi.NvInfo nv = WatchApi.fetchNvComment(id);
                    if (nv == null) return;
                    final Danmaku.Result res = Danmaku.fetchEx(nv, pages, new Danmaku.Progress() {
                        @Override public void onProgress(final int total) {
                            if (pages <= 0 || gen != commentGen) return;
                            runOnUiThread(new Runnable() {
                                @Override public void run() {
                                    uiStatus(getString(R.string.status_comment_boost_progress, total));
                                }
                            });
                        }
                    });
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (gen != commentGen) return; // superseded by a newer fetch
                            danmakuView.setComments(res.list);
                            if (danmakuOn) danmakuView.start();
                            if (pages > 0) {
                                if (res.loginRequired) {
                                    uiStatus(getString(R.string.status_comment_login_required, res.list.size()));
                                } else {
                                    uiStatus(getString(R.string.status_comment_count, res.list.size(), res.totalAvailable));
                                }
                            }
                        }
                    });
                } catch (Exception ignored) {
                    // comments are optional; playback continues without them
                }
            }
        }).start();
    }

    @Override
    protected void onResume() {
        super.onResume();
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
        fsButton.setText(on ? R.string.action_restore_screen : R.string.action_fullscreen);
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
            Method m = decor.getClass().getMethod("setSystemUiVisibility", int.class);
            // SYSTEM_UI_FLAG_LOW_PROFILE(1) | HIDE_NAVIGATION(2) | FULLSCREEN(4)
            m.invoke(decor, fullscreenOn ? (1 | 2 | 4) : 0);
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

    private void playFile() {
        File f = engine.getTsFile();
        if (f.exists()) {
            playbackStarted = true;
            videoView.setVideoPath(f.getAbsolutePath());
            videoView.requestFocus();
            videoView.start();
            uiStatus(getString(R.string.player_status_playing_file, f.getName()));
        }
    }

    private void setBoostLabel() {
        if (boostButton == null) return;
        if (boostLabels == null || boostLabels.length == 0) {
            boostLabels = Res.array(R.array.comment_boost_labels);
        }
        String label = (pageIndex < boostLabels.length) ? boostLabels[pageIndex] : null;
        if (label == null || label.isEmpty()) label = getString(R.string.comment_boost_default);
        boostButton.setText(label);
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
    }
}

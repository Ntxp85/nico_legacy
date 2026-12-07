package com.xp.nicoics;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.res.Configuration;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.VideoView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.Locale;

public class PlayerActivity extends Activity {
    private static final String TAG = "NicoPlayer";

    private VideoView videoView;
    private FrameLayout videoHost;
    private DanmakuView danmakuView;
    private View controls;
    private SeekBar seekBar;
    private ImageButton modeButton;
    private ImageButton playPauseButton;
    private static final int[] PAGE_LEVELS = {0, 3, 6, 10, 30};
    private static final int SEEK_STEP_MS = 10000;
    private static final int SEEK_PLACEHOLDER_MAX = 1000;
    private static final long CONTROLS_HIDE_DELAY_MS = 2000;
    private int pageIndex = 0;
    private int commentGen = 0;
    private boolean danmakuOn = true;
    private PlayerEngine engine;
    private StreamServer server;
    private String videoId;
    private boolean lowMode = false;
    private boolean playbackStarted = false;
    private volatile boolean readyReached;
    private volatile int cachedDurationMs = -1;
    private volatile int lastPositionMs;
    private volatile boolean lastPlaying;
    private volatile boolean positionFetching;
    private boolean seekConsumedTap;
    private AlertDialog downloadDialog;
    private ProgressBar downloadBar;
    private TextView downloadText;
    private TextView downloadPercent;
    private String currentSource;
    private boolean fullscreen = false;
    private boolean playerDead = false;
    private final java.util.ArrayList<Object> abandonedPlayers = new java.util.ArrayList<Object>();
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private static java.lang.reflect.Field fMediaPlayer, fCurrentState, fTargetState;

    private void detachDeadPlayer() {
        try {
            if (fMediaPlayer == null) {
                fMediaPlayer = VideoView.class.getDeclaredField("mMediaPlayer");
                fMediaPlayer.setAccessible(true);
                fCurrentState = VideoView.class.getDeclaredField("mCurrentState");
                fCurrentState.setAccessible(true);
                fTargetState = VideoView.class.getDeclaredField("mTargetState");
                fTargetState.setAccessible(true);
            }
            Object dead = fMediaPlayer.get(videoView);
            if (dead != null) {
                fMediaPlayer.set(videoView, null);
                abandonedPlayers.add(dead);
            }
            fCurrentState.setInt(videoView, 0);
            fTargetState.setInt(videoView, 0);
        } catch (Throwable ignored) {
        }
    }

    private final Runnable hideControls = new Runnable() {
        @Override public void run() { hideControlsNow(); }
    };

    private final Runnable syncSeekBar = new Runnable() {
        @Override public void run() {
            if (!controlsVisible()) return;
            int pos = readPosition();
            if (cachedDurationMs <= 0 && videoView != null && !playerDead) {
                try {
                    int d = videoView.getDuration();
                    if (d > 0) cachedDurationMs = d;
                } catch (Throwable ignored) {
                }
            }
            if (cachedDurationMs <= 0 && engine != null && engine.durationMs > 0) {
                cachedDurationMs = engine.durationMs;
            }
            int dur = cachedDurationMs;
            if (seekBar != null) {
                if (dur > 0) {
                    if (seekBar.getMax() != dur) seekBar.setMax(dur);
                    seekBar.setProgress(Math.min(pos, dur));
                } else if (seekBar.getMax() <= 0) {
                    seekBar.setMax(SEEK_PLACEHOLDER_MAX);
                }
            }
            TextView label = (TextView) findViewById(R.id.position_label);
            if (label != null) {
                label.setText(formatTime(pos) + " / " + formatTime(dur));
            }
            lastPlaying = playingNow();
            updatePlayPauseLabel();
            uiHandler.postDelayed(this, 500);
        }
    };

    private int readPosition() {
        if (positionFetching) return lastPositionMs;
        if (videoView == null || playerDead) return lastPositionMs;
        positionFetching = true;
        new Thread(new Runnable() {
            @Override public void run() {
                int p = 0;
                try {
                    VideoView v = videoView;
                    if (v != null && !playerDead) p = v.getCurrentPosition();
                } catch (Throwable ignored) {
                }
                lastPositionMs = p;
                positionFetching = false;
            }
        }, "position-read").start();
        return lastPositionMs;
    }

    private boolean controlsVisible() {
        return controls != null && controls.getVisibility() == View.VISIBLE;
    }

    private static String formatTime(int ms) {
        if (ms < 0) ms = 0;
        int total = ms / 1000;
        int sec = total % 60;
        int min = (total / 60) % 60;
        int hour = total / 3600;
        if (hour > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", hour, min, sec);
        }
        return String.format(Locale.US, "%d:%02d", min, sec);
    }

    private final Runnable hideFsButton = new Runnable() {
        @Override public void run() {
        }
    };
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

        videoHost = (FrameLayout) findViewById(R.id.video_host);
        danmakuView = (DanmakuView) findViewById(R.id.danmaku_view);
        danmakuView.setProvider(new DanmakuView.PositionProvider() {
            @Override public int positionMs() {
                VideoView v = videoView;
                if (v == null || playerDead) return 0;
                try {
                    return v.getCurrentPosition();
                } catch (Exception ignored) {
                    return 0;
                }
            }
        });
        controls = findViewById(R.id.controls);
        seekBar = (SeekBar) findViewById(R.id.seek_bar);
        modeButton = (ImageButton) findViewById(R.id.mode_button);
        playPauseButton = (ImageButton) findViewById(R.id.play_pause_button);
        modeButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { cycleMode(); }
        });
        findViewById(R.id.back_button).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        playPauseButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { togglePlayPause(); }
        });
        findViewById(R.id.rewind_button).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { seekBy(-SEEK_STEP_MS); }
        });
        findViewById(R.id.forward_button).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { seekBy(SEEK_STEP_MS); }
        });
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser) seekTo(progress);
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {
                uiHandler.removeCallbacks(hideControls);
            }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                scheduleHideControls();
            }
        });
        updateModeLabel();
        seekBackIndicator = (TextView) findViewById(R.id.seek_back_indicator);
        seekFwdIndicator = (TextView) findViewById(R.id.seek_fwd_indicator);
        gestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDoubleTap(MotionEvent e) {
                seekConsumedTap = true;
                doSeekGesture(e.getX() < videoView.getWidth() / 2 ? -1 : 1);
                return false;
            }
        });
        installVideoView();

        videoId = getIntent().getStringExtra("video_id");
        if (videoId == null) {
            uiStatus(getString(R.string.player_no_video_id));
            return;
        }

        startCommentFetch();

        startEngineAndServer();
    }

    private void installVideoView() {
        videoView = new VideoView(this);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        lp.gravity = android.view.Gravity.CENTER;
        videoHost.addView(videoView, 0, lp);
        videoView.setForegroundGravity(android.view.Gravity.CENTER);
        videoView.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(MediaPlayer mp) {
                try {
                    int d = mp.getDuration();
                    if (d > 0) cachedDurationMs = d;
                } catch (Throwable ignored) {
                }
            }
        });
        videoView.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View view, MotionEvent event) {
                gestureDetector.onTouchEvent(event);
                if (event.getAction() == MotionEvent.ACTION_DOWN) {
                    seekConsumedTap = false;
                } else if (event.getAction() == MotionEvent.ACTION_UP) {
                    if (!seekConsumedTap) toggleControls();
                    seekConsumedTap = false;
                }
                return true;
            }
        });
        videoView.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                boolean first = !playerDead;
                playerDead = true;
                if (first) detachDeadPlayer();
                if (first) {
                    String summary = (engine != null && engine.streamSummary != null
                            && !engine.streamSummary.isEmpty())
                            ? engine.streamSummary : videoId;
                    uiStatus(getString(R.string.player_error, what, extra, getString((engine != null && engine.isComplete())
                                    ? R.string.player_error_try_file
                                    : R.string.player_error_wait_file), summary));
                    exportTsFiles();
                }
                return true;
            }
        });
        danmakuView.setVideoView(videoView);
    }

    private void attachSource(Uri uri, String path) {
        if (playerDead) {
            uiStatus(getString(R.string.player_error_dead));
            return;
        }
        playbackStarted = true;
        if (uri != null) {
            currentSource = uri.toString();
            videoView.setVideoURI(uri);
        } else {
            currentSource = path;
            videoView.setVideoPath(path);
        }
        videoView.requestFocus();
        videoView.start();
    }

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
                    } catch (Exception ignored) {
                    }
                }
                if (copied > 0) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            uiStatus(getString(R.string.player_ts_exported, id));
                        }
                    });
                }
            }
        }).start();
    }

    private void doSeekGesture(int side) {
        if (playerDead || videoView == null) return;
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
            uiHandler.removeCallbacks(hideFsButton);
        }
    }

    private void startEngineAndServer() {
        if (server != null) {
            server.stop();
            server = null;
        }
        if (engine != null) engine.cancel();
        playbackStarted = false;
        readyReached = false;
        cachedDurationMs = -1;
        engine = new PlayerEngine(getCacheDir(), videoId, lowMode);

        if (engine.isComplete()) {
            uiStatus(getString(lowMode ? R.string.player_status_cached_low : R.string.player_status_cached));
            playFile();
            return;
        }

        try {
            server = new StreamServer(engine.getTsFile(), engine);
            final int port = server.start();
            engine.start(new PlayerEngine.Listener() {
                @Override public void onStatus(final String text) { uiStatus(text); }
                @Override public void onProgress(int done, int total) {
                    if (readyReached) return;
                    showDownloadProgress(done, total);
                }
                @Override public void onReady() {
                    readyReached = true;
                    dismissDownloadProgress();
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (!playbackStarted) {
                                attachSource(Uri.parse("http://127.0.0.1:" + port + "/stream.ts"), null);
                            }
                        }
                    });
                }
                @Override public void onDone(File tsFile) {
                    dismissDownloadProgress();
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            uiStatus(getString(R.string.player_status_done));
                        }
                    });
                }
                @Override public void onError(final String message) {
                    dismissDownloadProgress();
                    uiStatus(getString(R.string.player_status_failed, message));
                }
            });
        } catch (Exception e) {
            uiStatus(getString(R.string.player_status_start_failed, Text.errorName(e)));
        }
    }

    private void startCommentFetch() {
        final String id = videoId;
        final int pages = PAGE_LEVELS[pageIndex];
        final int gen = ++commentGen;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    WatchApi.NvInfo nv = WatchApi.fetchNvComment(id);
                    if (nv == null) {
                        return;
                    }
                    final Danmaku.Result res = Danmaku.fetchEx(nv, pages, null);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (gen != commentGen) return;
                            danmakuView.setComments(res.list);
                            if (danmakuOn) danmakuView.start();
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
        }).start();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) setSystemUiVisibility(true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        setSystemUiVisibility(true);
        resumeVideoPlayback();
        if (danmakuOn && danmakuView != null && danmakuView.hasComments()) danmakuView.start();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (danmakuView != null) danmakuView.stop();
        pauseVideoPlayback();
    }

    private void pauseVideoPlayback() {
        if (videoView == null || playerDead) return;
        try {
            if (videoView.isPlaying()) videoView.pause();
        } catch (Throwable ignored) {
        }
    }

    private void resumeVideoPlayback() {
        if (videoView == null || playerDead || !playbackStarted) return;
        try {
            if (!videoView.isPlaying()) videoView.start();
        } catch (Throwable ignored) {
        }
    }

    public void setFullscreen(boolean on) {
        fullscreen = on;
        if (on) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        }
        hideControlsNow();
        setSystemUiVisibility(on);
        if (videoView != null) videoView.requestFocus();
    }

    private void setSystemUiVisibility(boolean fullscreenOn) {
        try {
            View decor = getWindow().getDecorView();
            Method m = decor.getClass().getMethod("setSystemUiVisibility", int.class);
            m.invoke(decor, SYSTEM_UI_IMMERSIVE);
        } catch (Exception ignored) {
        }
    }

    private static final int SYSTEM_UI_IMMERSIVE = 0x100 | 0x200 | 0x400 | 0x2 | 0x4 | 0x1000;

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) setFullscreen(true);
        else if (newConfig.orientation == Configuration.ORIENTATION_PORTRAIT) setFullscreen(false);
        resumeAfterSurfaceChange();
    }

    private void resumeAfterSurfaceChange() {
        if (videoView == null || playerDead) return;
        final int resumeAt = lastPositionMs;
        final boolean wasPlaying = lastPlaying;
        videoView.post(new Runnable() {
            @Override public void run() {
                if (videoView == null || playerDead) return;
                try {
                    if (resumeAt > 0) videoView.seekTo(resumeAt);
                    if (wasPlaying) videoView.start();
                } catch (Throwable ignored) {
                }
            }
        });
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
        if (engine == null) return;
        File f = engine.getTsFile();
        if (!f.exists()) return;
        String path = f.getAbsolutePath();
        if (playbackStarted && path.equals(currentSource)) {
            return;
        }
        attachSource(null, path);
        uiStatus(getString(R.string.player_status_playing_file, f.getName()));
    }

    private void showDownloadProgress(final int done, final int total) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (isFinishing()) return;
                if (downloadDialog == null) {
                    View body = getLayoutInflater().inflate(R.layout.dialog_download, null);
                    downloadBar = (ProgressBar) body.findViewById(R.id.download_bar);
                    downloadText = (TextView) body.findViewById(R.id.download_status);
                    downloadPercent = (TextView) body.findViewById(R.id.download_percent);
                    downloadDialog = new AlertDialog.Builder(PlayerActivity.this)
                            .setTitle(R.string.player_download_title)
                            .setView(body)
                            .setNegativeButton(R.string.account_close, new DialogInterface.OnClickListener() {
                                @Override public void onClick(DialogInterface d, int which) {
                                    d.dismiss();
                                }
                            })
                            .create();
                    downloadDialog.setCanceledOnTouchOutside(false);
                    downloadDialog.setCancelable(false);
                    downloadDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
                        @Override public void onDismiss(DialogInterface d) { downloadDialog = null; }
                    });
                    downloadDialog.show();
                }
                int pct = (total > 0) ? (int) (done * 100L / total) : 0;
                if (downloadBar != null) downloadBar.setProgress(pct);
                if (downloadText != null) {
                    downloadText.setText(getString(R.string.player_download_progress, done, total));
                }
                if (downloadPercent != null) {
                    downloadPercent.setText(getString(R.string.player_download_percent, pct));
                }
            }
        });
    }

    private void dismissDownloadProgress() {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (downloadDialog != null) {
                    downloadDialog.dismiss();
                    downloadDialog = null;
                }
            }
        });
    }

    private void cycleMode() {
        boolean canBoost = GuestHttps.hasCookie("user_session");
        if (!danmakuOn) {
            danmakuOn = true;
            pageIndex = 0;
        } else if (canBoost && pageIndex < PAGE_LEVELS.length - 1) {
            pageIndex++;
        } else if (canBoost) {
            pageIndex = 0;
            danmakuOn = false;
        } else {
            danmakuOn = false;
        }
        danmakuView.setVisibility(danmakuOn ? View.VISIBLE : View.GONE);
        if (danmakuOn) {
            danmakuView.start();
            startCommentFetch();
        } else {
            danmakuView.stop();
        }
        updateModeLabel();
        scheduleHideControls();
    }

    private void updateModeLabel() {
        if (modeButton == null) return;
        int res;
        if (!danmakuOn) {
            res = R.drawable.ic_comments_disabled;
        } else {
            switch (pageIndex) {
                case 1: res = R.drawable.ic_short_text; break;
                case 2: res = R.drawable.ic_notes; break;
                case 3: res = R.drawable.ic_subject; break;
                case 4: res = R.drawable.ic_comment; break;
                default: res = R.drawable.ic_mode_comment; break;
            }
        }
        modeButton.setImageResource(res);
    }

    private void togglePlayPause() {
        if (videoView == null || playerDead) return;
        try {
            if (videoView.isPlaying()) {
                videoView.pause();
            } else {
                videoView.start();
            }
        } catch (Throwable ignored) {
        }
        updatePlayPauseLabel();
        scheduleHideControls();
    }

    private boolean playingNow() {
        try {
            return videoView != null && !playerDead && videoView.isPlaying();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void updatePlayPauseLabel() {
        if (playPauseButton == null) return;
        boolean playing = false;
        try {
            playing = videoView != null && !playerDead && videoView.isPlaying();
        } catch (Throwable ignored) {
        }
        playPauseButton.setImageResource(playing ? R.drawable.ic_pause_circle : R.drawable.ic_play_arrow);
        playPauseButton.setContentDescription(getString(
                playing ? R.string.player_pause : R.string.player_play));
    }

    private void seekBy(int deltaMs) {
        if (videoView == null || playerDead) return;
        int dur = cachedDurationMs;
        int pos = lastPositionMs;
        if (dur <= 0) return;
        int target = pos + deltaMs;
        if (target < 0) target = 0;
        if (target > dur) target = dur;
        seekTo(target);
        scheduleHideControls();
    }

    private void seekTo(int ms) {
        if (videoView == null || playerDead) return;
        try {
            videoView.seekTo(ms);
        } catch (Throwable ignored) {
        }
    }

    private void toggleControls() {
        if (controls.getVisibility() == View.VISIBLE) {
            hideControlsNow();
        } else {
            controls.setVisibility(View.VISIBLE);
            updatePlayPauseLabel();
            updateModeLabel();
            uiHandler.removeCallbacks(syncSeekBar);
            uiHandler.post(syncSeekBar);
            scheduleHideControls();
        }
    }

    private void scheduleHideControls() {
        uiHandler.removeCallbacks(hideControls);
        uiHandler.postDelayed(hideControls, CONTROLS_HIDE_DELAY_MS);
    }

    private void hideControlsNow() {
        setSystemUiVisibility(true);
        controls.setVisibility(View.GONE);
        uiHandler.removeCallbacks(hideControls);
        uiHandler.removeCallbacks(syncSeekBar);
    }

    private void uiStatus(String text) {
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (danmakuView != null) danmakuView.stop();
        if (server != null) server.stop();
        if (engine != null && !engine.isComplete()) engine.cancel();
        videoView = null;
    }
}

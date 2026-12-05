package com.xp.nicoics;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

/**
 * Playback quality selection. The user picks a mode (persisted in
 * SharedPreferences); AUTO derives a target height from the device
 * (CPU cores / max frequency / heap size) so strong devices get
 * 720p-480p, mid devices 360p, and weak/old devices lower rungs
 * instead of the previous "always the lowest stream" behaviour.
 *
 * targetHeight semantics (consumed by WatchApi.resolve):
 *   >0 : prefer that exact height (normal variant first)
 *    0 : lowest stream available
 *   -1 : legacy standard preference (360p table)
 */
public class Quality {

    public static final int AUTO = 0;
    public static final int Q720 = 1;
    public static final int Q480 = 2;
    public static final int Q360 = 3;
    public static final int Q240 = 4;
    public static final int LOWEST = 5;

    /** Cycle order for the quality buttons. */
    public static final int[] ORDER = {AUTO, Q720, Q480, Q360, Q240, LOWEST};

    private static final String PREFS = "nico_legacy";
    private static final String KEY = "quality_mode";

    public static int load(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int m = p.getInt(KEY, AUTO);
        return (m >= AUTO && m <= LOWEST) ? m : AUTO;
    }

    public static void save(Context c, int mode) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        p.edit().putInt(KEY, mode).commit();
    }

    // Light decode mode (FFmpeg frame/loop-filter skipping; lowres
    // was dropped — this FFmpeg build's H.264 decoder ignores it)
    // lives in the same prefs file: 0=AUTO / 1=always ON / 2=always OFF.
    public static final int LIGHT_AUTO = 0;
    public static final int LIGHT_ON = 1;
    public static final int LIGHT_OFF = 2;

    /** Menu order for the light-mode group. */
    public static final int[] LIGHT_ORDER = {LIGHT_AUTO, LIGHT_ON, LIGHT_OFF};

    private static final String LIGHT_KEY = "light_mode";

    public static int loadLightMode(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int m = p.getInt(LIGHT_KEY, LIGHT_AUTO);
        return (m >= LIGHT_AUTO && m <= LIGHT_OFF) ? m : LIGHT_AUTO;
    }

    public static void saveLightMode(Context c, int mode) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        p.edit().putInt(LIGHT_KEY, mode).commit();
    }

    public static String lightLabel(int mode) {
        switch (mode) {
            case LIGHT_ON: return "ON";
            case LIGHT_OFF: return "OFF";
            default: return "自動";
        }
    }

    /**
     * AUTO light-decode decision, from the same device info as
     * autoTargetHeight(): a single core, or a max frequency below
     * 1.2GHz, means the software decoder needs the help.
     * IS03 (QSD8250, 1 core, 1GHz) -> ON.
     */
    public static boolean autoLightOn() {
        if (cpuCoreCount() <= 1) return true;
        long freqKhz = cpuMaxFreqKhz();
        return freqKhz > 0 && freqKhz < 1200000;
    }

    /** Resolved light-decode on/off for the saved mode. */
    public static boolean lightEnabled(Context c) {
        switch (loadLightMode(c)) {
            case LIGHT_ON: return true;
            case LIGHT_OFF: return false;
            default: return autoLightOn();
        }
    }

    // Danmaku on/off lives in the same prefs file so the stock player
    // and the FF player share one switch.
    private static final String DANMAKU_KEY = "danmaku_on";

    public static boolean loadDanmakuOn(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return p.getBoolean(DANMAKU_KEY, true);
    }

    public static void saveDanmakuOn(Context c, boolean on) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        p.edit().putBoolean(DANMAKU_KEY, on).commit();
    }

    public static String label(int mode) {
        switch (mode) {
            case Q720: return "720p";
            case Q480: return "480p";
            case Q360: return "360p";
            case Q240: return "240p";
            case LOWEST: return "最低";
            default: return "自動";
        }
    }

    /** Button text, e.g. "画質:自動(360p)" / "画質:720p" / "画質:最低". */
    public static String buttonLabel(int mode) {
        if (mode == AUTO) return "画質:自動(" + heightLabel(autoTargetHeight()) + ")";
        return "画質:" + label(mode);
    }

    public static String heightLabel(int h) {
        return (h > 0) ? (h + "p") : "最低";
    }

    public static int next(int mode) {
        for (int i = 0; i < ORDER.length; i++) {
            if (ORDER[i] == mode) return ORDER[(i + 1) % ORDER.length];
        }
        return AUTO;
    }

    /** Cache-file suffix per mode (keeps each quality's cache separate). */
    public static String suffix(int mode) {
        switch (mode) {
            case Q720: return "_q720";
            case Q480: return "_q480";
            case Q360: return "_q360";
            case Q240: return "_q240";
            case LOWEST: return "_low";
            default: return "_qauto";
        }
    }

    /** WatchApi target height for a mode (0 = lowest, never -1 here). */
    public static int targetHeight(int mode) {
        switch (mode) {
            case Q720: return 720;
            case Q480: return 480;
            case Q360: return 360;
            case Q240: return 240;
            case LOWEST: return 0;
            default: return autoTargetHeight();
        }
    }

    /**
     * AUTO target height from device specs:
     *   cores>=4 and freq>=1.5GHz -> 720
     *   cores>=2                   -> 480
     *   freq unknown               -> 360
     *   freq>=700MHz               -> 360
     *   freq<700MHz                -> 240 (or lowest if heap < 24MB)
     * IS03 (QSD8250, 1 core, 1GHz) -> 360.
     */
    public static int autoTargetHeight() {
        int cores = cpuCoreCount();
        long freqKhz = cpuMaxFreqKhz();
        long maxMem = Runtime.getRuntime().maxMemory();
        if (cores >= 4 && freqKhz >= 1500000) return 720;
        if (cores >= 2) return 480;
        if (freqKhz < 0) return 360;
        if (freqKhz >= 700000) return 360;
        if (maxMem > 0 && maxMem < 24L * 1024 * 1024) return 0;
        return 240;
    }

    private static int cpuCoreCount() {
        try {
            File dir = new File("/sys/devices/system/cpu/");
            String[] names = dir.list();
            if (names == null) return 1;
            int n = 0;
            for (String s : names) {
                if (s.length() > 3 && s.startsWith("cpu")) {
                    boolean digits = true;
                    for (int i = 3; i < s.length(); i++) {
                        if (!Character.isDigit(s.charAt(i))) { digits = false; break; }
                    }
                    if (digits) n++;
                }
            }
            return (n > 0) ? n : 1;
        } catch (Exception e) {
            return 1;
        }
    }

    /** cpu0 max frequency in kHz, or -1 when unknown. */
    private static long cpuMaxFreqKhz() {
        BufferedReader r = null;
        try {
            r = new BufferedReader(new FileReader(
                    "/sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq"));
            String line = r.readLine();
            if (line == null) return -1;
            return Long.parseLong(line.trim());
        } catch (Exception e) {
            return -1;
        } finally {
            if (r != null) { try { r.close(); } catch (Exception ignored) {} }
        }
    }
}

package com.xp.nicoics;

import java.util.ArrayList;

/**
 * Process-wide holder for the most recently fetched comment set.
 * PlayerActivity fetches comments for its own overlay; the FFmpeg
 * player is the main playback path on Android 2.x, so it reuses
 * that result instead of running a second, competing fetch on a
 * single-core device (and if the FF player is launched directly,
 * it fills the cache itself for next time).
 */
public class DanmakuCache {
    public static volatile String videoId = null;
    public static volatile ArrayList<Danmaku.Comment> list = null;

    public static void put(String id, ArrayList<Danmaku.Comment> comments) {
        videoId = id;
        list = comments;
    }

    /** Comments for id, or null if the cache holds another video's. */
    public static ArrayList<Danmaku.Comment> get(String id) {
        if (id != null && id.equals(videoId)) return list;
        return null;
    }
}

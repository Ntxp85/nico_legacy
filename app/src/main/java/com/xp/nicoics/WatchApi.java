package com.xp.nicoics;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Resolves a video id to playable domand HLS tracks using the watch API
 * (v3_guest without login, v3 with a user_session cookie), following the
 * same flow the web player / yt-dlp use:
 *   GET  www.nicovideo.jp/api/watch/v3[_guest]/<id>
 *   POST nvapi.nicovideo.jp/v1/watch/<id>/access-rights/hls  -> contentUrl
 *   GET  master playlist -> per-quality media playlists
 */
public class WatchApi {

    public static class LoginRequired extends IOException {
        public LoginRequired(String msg) { super(msg); }
    }

    public static class Track {
        public String playlistUrl;
        public String initUrl;
        public String keyUrl;
        public byte[] keyIv; // may be null -> use media sequence
        public List<String> segments = new ArrayList<String>();
        /** Parallel to segments: #EXTINF durations in seconds (6.0 fallback). */
        public List<Double> segmentDurations = new ArrayList<Double>();
    }

    public static class PlayInfo {
        public String title;
        public Track video;
        public Track audio;
        public String videoId;
        public String audioId;
    }

    /** Comment (nvComment) parameters from the watch API, for danmaku. */
    public static class NvInfo {
        public String server;
        public String paramsJson;
        public String threadKey;
        public String videoId;
    }

    /** Lightweight watch-API call that only extracts the nvComment info. */
    public static NvInfo fetchNvComment(String videoId) throws IOException {
        boolean loggedIn = GuestHttps.hasCookie("user_session");
        String path = loggedIn ? "v3" : "v3_guest";
        String url = "https://www.nicovideo.jp/api/watch/" + path + "/" + videoId
                + "?actionTrackId=AAAAAAAAAA_" + System.currentTimeMillis();
        GuestHttps.Response r = GuestHttps.get(url, frontendHeaders());
        JSONObject data;
        try {
            data = new JSONObject(r.text()).optJSONObject("data");
        } catch (Exception e) {
            return null;
        }
        if (data == null) return null;
        JSONObject comment = data.optJSONObject("comment");
        JSONObject nv = (comment != null) ? comment.optJSONObject("nvComment") : null;
        if (nv == null) return null;
        NvInfo info = new NvInfo();
        info.videoId = videoId;
        info.server = nv.optString("server", "https://public.nvcomment.nicovideo.jp");
        info.threadKey = nv.optString("threadKey", "");
        JSONObject params = nv.optJSONObject("params");
        info.paramsJson = (params != null) ? params.toString() : null;
        if (info.threadKey.length() == 0 || info.paramsJson == null) return null;
        return info;
    }

    private static Map<String, String> frontendHeaders() {
        Map<String, String> h = new HashMap<String, String>();
        h.put("X-Frontend-ID", "6");
        h.put("X-Frontend-Version", "0");
        return h;
    }

    public static PlayInfo resolve(String videoId) throws IOException {
        return resolve(videoId, false);
    }

    /** Height token of a track id ("video-h264-360p-low" -> 360), or -1. */
    private static int heightOf(String id) {
        int best = -1;
        for (int i = 0; i < id.length(); i++) {
            if (!Character.isDigit(id.charAt(i))) continue;
            int j = i, v = 0;
            while (j < id.length() && Character.isDigit(id.charAt(j))) {
                v = v * 10 + (id.charAt(j) - '0');
                j++;
            }
            if (j < id.length() && id.charAt(j) == 'p' && v >= 100 && v <= 4320) best = v;
            i = j;
        }
        return best;
    }

    private static int kbpsOf(String id) {
        int k = id.indexOf("kbps");
        if (k < 0) return -1;
        int j = k - 1, v = 0, mul = 1;
        while (j >= 0 && Character.isDigit(id.charAt(j))) {
            v += (id.charAt(j) - '0') * mul;
            mul *= 10;
            j--;
        }
        return v;
    }

    /**
     * Video preference for old hardware: 360p first, then 480p/240p, and only
     * then the heavy rungs (540p < 720p < 1080p). At equal height the plain
     * variant beats "-low", which beats "-lowest". forceLowest inverts this:
     * the smallest stream available wins.
     */
    private static int videoScore(String id, boolean forceLowest) {
        int h = heightOf(id);
        boolean lowest = id.contains("lowest");
        boolean low = id.contains("-low");
        if (forceLowest) {
            int base = (h > 0) ? (10000 - h) : 5000;
            return base + (lowest ? 100 : 0);
        }
        int base;
        if (h == 360) base = 100;
        else if (h == 480) base = 90;
        else if (h == 240) base = 85;
        else if (h == 144) base = 80;
        else if (h == 540) base = 70;
        else if (h == 720) base = 50;
        else if (h > 720) base = 30;
        else if (h > 0) base = 60;
        else base = 40;
        if (lowest) base -= 6;
        else if (low) base -= 3;
        return base;
    }

    private static int audioScore(String id, boolean forceLowest) {
        int kbps = kbpsOf(id);
        if (kbps < 0) return 0;
        return forceLowest ? -kbps : kbps;
    }

    /**
     * Score for an explicit target height: the exact height wins, then
     * the closest height below it, then the closest above it. At equal
     * height the plain variant beats "-low", which beats "-lowest".
     */
    private static int videoScoreTarget(String id, int target) {
        int h = heightOf(id);
        int variant;
        if (id.contains("lowest")) variant = 10;
        else if (id.contains("-low")) variant = 20;
        else variant = 30;
        if (h <= 0) return 1000 + variant;
        int base;
        if (h == target) base = 100000;
        else if (h < target) base = 50000 - (target - h);
        else base = 40000 - (h - target);
        return base + variant;
    }

    public static PlayInfo resolve(String videoId, boolean forceLowest) throws IOException {
        return resolve(videoId, forceLowest ? 0 : -1);
    }

    /**
     * targetHeight: >0 prefer that height; 0 = lowest stream;
     * -1 = legacy standard preference (360p table). Audio is the
     * highest kbps except in lowest mode.
     */
    public static PlayInfo resolve(String videoId, int targetHeight) throws IOException {
        boolean loggedIn = GuestHttps.hasCookie("user_session");
        String path = loggedIn ? "v3" : "v3_guest";
        String url = "https://www.nicovideo.jp/api/watch/" + path + "/" + videoId
                + "?actionTrackId=AAAAAAAAAA_" + System.currentTimeMillis();
        GuestHttps.Response r = GuestHttps.get(url, frontendHeaders());
        String body = r.text();
        JSONObject root;
        try {
            root = new JSONObject(body);
        } catch (Exception e) {
            throw new IOException("watch API応答を解析できません (HTTP " + r.status + ")");
        }
        JSONObject meta = root.optJSONObject("meta");
        int status = (meta != null) ? meta.optInt("status", 0) : 0;
        JSONObject data = root.optJSONObject("data");
        if (status != 200 || data == null) {
            String reason = (data != null) ? data.optString("reasonCode", "") : "";
            String errorCode = (meta != null) ? meta.optString("errorCode", "") : "";
            if ("PREMIUM_ONLY".equals(reason) || "CHANNEL_MEMBER_ONLY".equals(reason)
                    || "PPV_VIDEO".equals(reason) || "HARMFUL_VIDEO".equals(reason)) {
                throw new LoginRequired("この動画はログインが必要です (" + reason + ")。メイン画面からログインしてください");
            }
            throw new IOException("watch APIエラー: " + errorCode + " " + reason + " (HTTP " + r.status + ")");
        }

        JSONObject mediaObj = data.optJSONObject("media");
        JSONObject domand = (mediaObj != null) ? mediaObj.optJSONObject("domand") : null;
        if (domand == null) throw new LoginRequired("再生用メディア情報がありません (ログインが必要な動画の可能性があります)");

        JSONArray videos = domand.optJSONArray("videos");
        JSONArray audios = domand.optJSONArray("audios");
        String accessKey = domand.optString("accessRightKey", "");
        JSONObject clientObj = data.optJSONObject("client");
        String trackId = (clientObj != null) ? clientObj.optString("watchTrackId", "") : "";
        List<String> videoIds = new ArrayList<String>();
        List<String> audioIds = new ArrayList<String>();
        String chosenVideo = null, chosenAudio = null;
        int bestVideoScore = Integer.MIN_VALUE;
        if (videos != null) {
            for (int i = 0; i < videos.length(); i++) {
                JSONObject v = videos.optJSONObject(i);
                if (v == null || !v.optBoolean("isAvailable")) continue;
                String id = v.optString("id", "");
                videoIds.add(id);
                int score = (targetHeight > 0) ? videoScoreTarget(id, targetHeight)
                        : videoScore(id, targetHeight == 0);
                if (score > bestVideoScore) { bestVideoScore = score; chosenVideo = id; }
            }
        }
        int bestAudioScore = Integer.MIN_VALUE;
        if (audios != null) {
            for (int i = 0; i < audios.length(); i++) {
                JSONObject a = audios.optJSONObject(i);
                if (a == null || !a.optBoolean("isAvailable")) continue;
                String id = a.optString("id", "");
                audioIds.add(id);
                int score = audioScore(id, targetHeight == 0);
                if (score > bestAudioScore) { bestAudioScore = score; chosenAudio = id; }
            }
        }
        if (chosenVideo == null || chosenAudio == null || accessKey.length() == 0) {
            throw new LoginRequired("利用可能な映像/音声がありません (ログインが必要な動画の可能性があります)");
        }

        // access-rights: request all available combos, like the web player does
        StringBuilder outputs = new StringBuilder("[");
        boolean first = true;
        for (String v : videoIds) {
            for (String a : audioIds) {
                if (!first) outputs.append(',');
                first = false;
                outputs.append("[\"").append(v).append("\",\"").append(a).append("\"]");
            }
        }
        outputs.append(']');
        Map<String, String> h = frontendHeaders();
        h.put("X-Access-Right-Key", accessKey);
        h.put("X-Request-With", "https://www.nicovideo.jp");
        h.put("Content-Type", "application/json");
        String arUrl = "https://nvapi.nicovideo.jp/v1/watch/" + videoId + "/access-rights/hls?actionTrackId="
                + java.net.URLEncoder.encode(trackId, "UTF-8");
        GuestHttps.Response ar = GuestHttps.post(arUrl, h, ("{\"outputs\":" + outputs + "}").getBytes("UTF-8"));
        String contentUrl;
        try {
            contentUrl = new JSONObject(ar.text()).getJSONObject("data").getString("contentUrl");
        } catch (Exception e) {
            throw new IOException("access-rights応答を解析できません (HTTP " + ar.status + "): " + abbrev(ar.text()));
        }

        // master playlist
        Map<String, String> ref = new HashMap<String, String>();
        ref.put("Referer", "https://www.nicovideo.jp/");
        GuestHttps.Response master = GuestHttps.get(contentUrl, ref);
        String masterText = master.text();
        String audioPlaylistUrl = null;
        String[] lines = masterText.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=AUDIO")
                    && line.contains("GROUP-ID=\"" + chosenAudio + "\"")) {
                audioPlaylistUrl = extractAttr(line, "URI");
            }
        }
        // Variant selection. The URI normally ends with "/<videoId>.m3u8"; match
        // that exactly (substring matching confuses "360p" with "360p-lowest",
        // and the old first-variant fallback could pick the heaviest stream in
        // the ladder, which old hardware decoders reject). Fallbacks, in order:
        // closest RESOLUTION height, then lowest BANDWIDTH.
        String videoPlaylistUrl = null;
        {
            String exact = null, exactAudio = null, byRes = null, byBw = null, firstUrl = null;
            int byResDiff = Integer.MAX_VALUE;
            long bwMin = Long.MAX_VALUE;
            int targetH = heightOf(chosenVideo);
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                if (!line.startsWith("#EXT-X-STREAM-INF")) continue;
                String u = null;
                for (int j = i + 1; j < lines.length; j++) {
                    String t = lines[j].trim();
                    if (t.length() == 0) continue;
                    u = t;
                    break;
                }
                if (u == null) continue;
                if (firstUrl == null) firstUrl = u;
                if (u.contains("/" + chosenVideo + ".m3u8")) {
                    if (exact == null) exact = u;
                    if (chosenAudio.equals(extractAttr(line, "AUDIO"))) exactAudio = u;
                }
                int resH = resHeightOf(line);
                if (targetH > 0 && resH > 0) {
                    int diff = Math.abs(resH - targetH) + (resH > targetH ? 500 : 0);
                    if (diff < byResDiff) { byResDiff = diff; byRes = u; }
                }
                long bw = bandwidthOf(line);
                if (bw > 0 && bw < bwMin) { bwMin = bw; byBw = u; }
            }
            videoPlaylistUrl = (exactAudio != null) ? exactAudio
                    : (exact != null) ? exact
                    : (byRes != null) ? byRes
                    : (byBw != null) ? byBw : firstUrl;
        }
        if (videoPlaylistUrl == null) throw new IOException("master playlistに映像が見つかりません");
        videoPlaylistUrl = resolveUri(contentUrl, videoPlaylistUrl);
        if (audioPlaylistUrl != null) audioPlaylistUrl = resolveUri(contentUrl, audioPlaylistUrl);

        PlayInfo info = new PlayInfo();
        info.videoId = chosenVideo;
        info.audioId = chosenAudio;
        JSONObject vObj = data.optJSONObject("video");
        info.title = (vObj != null) ? vObj.optString("title", videoId) : videoId;
        info.video = fetchTrack(videoPlaylistUrl);
        info.audio = (audioPlaylistUrl != null) ? fetchTrack(audioPlaylistUrl) : null;
        return info;
    }

    private static Track fetchTrack(String playlistUrl) throws IOException {
        GuestHttps.Response r = GuestHttps.get(playlistUrl, (Map<String, String>) null);
        String text = r.text();
        Track t = new Track();
        t.playlistUrl = playlistUrl;
        double pendingDur = 6.0;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("#EXTINF:")) {
                try {
                    String v = line.substring("#EXTINF:".length());
                    int comma = v.indexOf(',');
                    if (comma >= 0) v = v.substring(0, comma);
                    pendingDur = Double.parseDouble(v.trim());
                } catch (Exception ignored) {}
            } else if (line.startsWith("#EXT-X-MAP:")) {
                t.initUrl = resolveUri(playlistUrl, extractAttr(line, "URI"));
            } else if (line.startsWith("#EXT-X-KEY:") && line.contains("METHOD=AES-128")) {
                t.keyUrl = resolveUri(playlistUrl, extractAttr(line, "URI"));
                String iv = extractAttr(line, "IV");
                if (iv != null && iv.startsWith("0x") && iv.length() >= 34) {
                    t.keyIv = new byte[16];
                    for (int i = 0; i < 16; i++) {
                        t.keyIv[i] = (byte) Integer.parseInt(iv.substring(2 + i * 2, 4 + i * 2), 16);
                    }
                }
            } else if (line.length() > 0 && !line.startsWith("#")) {
                t.segments.add(resolveUri(playlistUrl, line));
                t.segmentDurations.add(pendingDur);
                pendingDur = 6.0;
            }
        }
        if (t.initUrl == null || t.segments.isEmpty()) throw new IOException("media playlistの解析に失敗しました");
        return t;
    }

    /** BANDWIDTH= of a STREAM-INF line (not AVERAGE-BANDWIDTH=), or -1. */
    private static long bandwidthOf(String line) {
        int i = line.indexOf("BANDWIDTH=");
        while (i >= 0) {
            if (i == 0 || line.charAt(i - 1) == ':' || line.charAt(i - 1) == ',') {
                int s = i + "BANDWIDTH=".length();
                int e = s;
                while (e < line.length() && Character.isDigit(line.charAt(e))) e++;
                try {
                    return Long.parseLong(line.substring(s, e));
                } catch (Exception ex) {
                    return -1;
                }
            }
            i = line.indexOf("BANDWIDTH=", i + 1);
        }
        return -1;
    }

    /** Height from RESOLUTION=WxH of a STREAM-INF line, or -1. */
    private static int resHeightOf(String line) {
        String res = extractAttr(line, "RESOLUTION");
        if (res == null) return -1;
        int x = res.indexOf('x');
        if (x < 0) return -1;
        try {
            return Integer.parseInt(res.substring(x + 1).trim());
        } catch (Exception e) {
            return -1;
        }
    }

    private static String extractAttr(String line, String name) {
        String key = name + "=\"";
        int i = line.indexOf(key);
        if (i < 0) {
            // unquoted (IV=0x...)
            String k2 = name + "=";
            int j = line.indexOf(k2);
            if (j < 0) return null;
            int s = j + k2.length();
            int e = s;
            while (e < line.length() && line.charAt(e) != ',') e++;
            return line.substring(s, e);
        }
        int s = i + key.length();
        int e = line.indexOf('"', s);
        return (e < 0) ? null : line.substring(s, e);
    }

    private static String resolveUri(String base, String rel) {
        if (rel == null) return null;
        if (rel.startsWith("http://") || rel.startsWith("https://")) return rel;
        return URI.create(base).resolve(rel).toString();
    }

    private static String abbrev(String s) {
        return (s.length() <= 200) ? s : s.substring(0, 200) + "…";
    }
}

package com.xp.nicoics;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class WatchApi {
    public static class LoginRequired extends RuntimeException {
        public LoginRequired(String msg) { super(msg); }
    }

    public static class Failure extends RuntimeException {
        public Failure(String message) { super(message); }
    }

    private static GuestHttps.Response get(String url, Map<String, String> headers) {
        try {
            return GuestHttps.get(url, headers);
        } catch (IOException e) {
            throw new Failure(Text.errorName(e));
        }
    }

    private static GuestHttps.Response post(String url, Map<String, String> headers, byte[] body) {
        try {
            return GuestHttps.post(url, headers, body);
        } catch (IOException e) {
            throw new Failure(Text.errorName(e));
        }
    }

    public static class Track {
        public String playlistUrl;
        public String initUrl;
        public String keyUrl;
        public byte[] keyIv; // may be null -> use media sequence
        public List<String> segments = new ArrayList<>();
    }

    public static class PlayInfo {
        public String title;
        public Track video;
        public Track audio;
        public String videoId;
        public String audioId;
        public int durationMs;
    }

    public static class NvInfo {
        public String server;
        public String paramsJson;
        public String threadKey;
        public String videoId;
    }

    public static NvInfo fetchNvComment(String videoId) {
        boolean loggedIn = GuestHttps.hasCookie("user_session");
        String path = loggedIn ? "v3" : "v3_guest";
        String url = "https://www.nicovideo.jp/api/watch/" + path + "/" + videoId
                + "?actionTrackId=AAAAAAAAAA_" + System.currentTimeMillis();
        GuestHttps.Response r;
        try {
            r = GuestHttps.get(url, frontendHeaders());
        } catch (IOException e) {
            throw new Failure(Text.errorName(e));
        }
        JSONObject data;
        try {
            data = new JSONObject(r.text()).optJSONObject("data");
        } catch (Exception ignored) {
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

    public static String fetchDescription(String videoId) {
        try {
            boolean loggedIn = GuestHttps.hasCookie("user_session");
            String path = loggedIn ? "v3" : "v3_guest";
            String url = "https://www.nicovideo.jp/api/watch/" + path + "/" + videoId
                    + "?actionTrackId=AAAAAAAAAA_" + System.currentTimeMillis();
            GuestHttps.Response r = get(url, frontendHeaders());
            JSONObject data = new JSONObject(r.text()).optJSONObject("data");
            JSONObject video = (data != null) ? data.optJSONObject("video") : null;
            if (video == null) return null;
            String desc = video.optString("description", "");
            return desc.length() == 0 ? null : desc;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Map<String, String> frontendHeaders() {
        Map<String, String> h = new HashMap<String, String>();
        h.put("X-Frontend-ID", "6");
        h.put("X-Frontend-Version", "0");
        return h;
    }

    public static boolean isPaidOnly(String videoId) {
        return videoId != null && videoId.startsWith("so");
    }

    private static Boolean premiumCache;

    public static boolean isPremium() {
        if (premiumCache != null) return premiumCache.booleanValue();
        boolean premium = false;
        if (GuestHttps.hasCookie("user_session")) {
            try {
                String url = "https://www.nicovideo.jp/api/watch/v3/"
                        + Constants.SESSION_CHECK_VIDEO_ID
                        + "?actionTrackId=AAAAAAAAAA_" + System.currentTimeMillis();
                GuestHttps.Response r = get(url, frontendHeaders());
                JSONObject data = new JSONObject(r.text()).optJSONObject("data");
                JSONObject viewer = (data != null) ? data.optJSONObject("viewer") : null;
                premium = (viewer != null) && viewer.optBoolean("isPremium", false);
            } catch (Throwable ignored) {
                premium = false;
            }
        }
        premiumCache = Boolean.valueOf(premium);
        return premium;
    }

    public static void forgetPremium() {
        premiumCache = null;
    }

    public static PlayInfo resolve(String videoId) {
        return resolve(videoId, false);
    }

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

    public static PlayInfo resolve(String videoId, boolean forceLowest) {
        boolean loggedIn = GuestHttps.hasCookie("user_session");
        String path = loggedIn ? "v3" : "v3_guest";
        String url = "https://www.nicovideo.jp/api/watch/" + path + "/" + videoId
                + "?actionTrackId=AAAAAAAAAA_" + System.currentTimeMillis();
        GuestHttps.Response r = get(url, frontendHeaders());
        String body = r.text();
        JSONObject root;
        try {
            root = new JSONObject(body);
        } catch (Exception ignored) {
            throw new Failure(Res.get(R.string.error_watch_parse, r.status));
        }
        JSONObject meta = root.optJSONObject("meta");
        int status = (meta != null) ? meta.optInt("status", 0) : 0;
        JSONObject data = root.optJSONObject("data");
        if (status != 200 || data == null) {
            String reason = (data != null) ? data.optString("reasonCode", "") : "";
            String errorCode = (meta != null) ? meta.optString("errorCode", "") : "";
            if ("PREMIUM_ONLY".equals(reason) || "CHANNEL_MEMBER_ONLY".equals(reason)
                    || "PPV_VIDEO".equals(reason) || "HARMFUL_VIDEO".equals(reason)) {
                throw new LoginRequired(Res.get(R.string.error_watch_login_required, reason));
            }
            throw new Failure(Res.get(R.string.error_watch_api, errorCode, reason, r.status));
        }

        JSONObject mediaObj = data.optJSONObject("media");
        JSONObject domand = (mediaObj != null) ? mediaObj.optJSONObject("domand") : null;
        if (domand == null) throw new LoginRequired(Res.get(R.string.error_watch_no_media));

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
                int score = videoScore(id, forceLowest);
                if (score > bestVideoScore) {
                    bestVideoScore = score;
                    chosenVideo = id;
                }
            }
        }
        int bestAudioScore = Integer.MIN_VALUE;
        if (audios != null) {
            for (int i = 0; i < audios.length(); i++) {
                JSONObject a = audios.optJSONObject(i);
                if (a == null || !a.optBoolean("isAvailable")) continue;
                String id = a.optString("id", "");
                audioIds.add(id);
                int score = audioScore(id, forceLowest);
                if (score > bestAudioScore) {
                    bestAudioScore = score;
                    chosenAudio = id;
                }
            }
        }
        if (chosenVideo == null || chosenAudio == null || accessKey.length() == 0) {
            throw new LoginRequired(Res.get(R.string.error_watch_no_tracks));
        }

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
                + Chars.encodeUrl(trackId);
        GuestHttps.Response ar = post(arUrl, h, Chars.encode("{\"outputs\":" + outputs + "}", "UTF-8"));
        String contentUrl;
        try {
            contentUrl = new JSONObject(ar.text()).getJSONObject("data").getString("contentUrl");
        } catch (Exception ignored) {
            throw new Failure(Res.get(R.string.error_access_rights_parse, ar.status, abbrev(ar.text())));
        }

        Map<String, String> ref = new HashMap<>();
        ref.put("Referer", "https://www.nicovideo.jp/");
        GuestHttps.Response master = get(contentUrl, ref);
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
                    if (diff < byResDiff) {
                        byResDiff = diff;
                        byRes = u;
                    }
                }
                long bw = bandwidthOf(line);
                if (bw > 0 && bw < bwMin) {
                    bwMin = bw;
                    byBw = u;
                }
            }
            videoPlaylistUrl = (exactAudio != null) ? exactAudio
                    : (exact != null) ? exact
                    : (byRes != null) ? byRes
                    : (byBw != null) ? byBw : firstUrl;
        }
        if (videoPlaylistUrl == null) throw new Failure(Res.get(R.string.error_master_no_video));
        videoPlaylistUrl = resolveUri(contentUrl, videoPlaylistUrl);
        if (audioPlaylistUrl != null) audioPlaylistUrl = resolveUri(contentUrl, audioPlaylistUrl);

        PlayInfo info = new PlayInfo();
        info.videoId = chosenVideo;
        info.audioId = chosenAudio;
        JSONObject vObj = data.optJSONObject("video");
        info.title = (vObj != null) ? vObj.optString("title", videoId) : videoId;
        info.durationMs = (vObj != null) ? vObj.optInt("duration", 0) * 1000 : 0;
        info.video = fetchTrack(videoPlaylistUrl);
        info.audio = (audioPlaylistUrl != null) ? fetchTrack(audioPlaylistUrl) : null;
        return info;
    }

    private static Track fetchTrack(String playlistUrl) {
        GuestHttps.Response r = get(playlistUrl, (Map<String, String>) null);
        String text = r.text();
        Track t = new Track();
        t.playlistUrl = playlistUrl;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("#EXT-X-MAP:")) {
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
            }
        }
        if (t.initUrl == null || t.segments.size() == 0) {
            throw new Failure(Res.get(R.string.error_media_playlist));
        }
        return t;
    }

    private static long bandwidthOf(String line) {
        int i = line.indexOf("BANDWIDTH=");
        while (i >= 0) {
            if (i == 0 || line.charAt(i - 1) == ':' || line.charAt(i - 1) == ',') {
                int s = i + "BANDWIDTH=".length();
                int e = s;
                while (e < line.length() && Character.isDigit(line.charAt(e))) e++;
                try {
                    return Long.parseLong(line.substring(s, e));
                } catch (Exception ignored) {
                    return -1;
                }
            }
            i = line.indexOf("BANDWIDTH=", i + 1);
        }
        return -1;
    }

    private static int resHeightOf(String line) {
        String res = extractAttr(line, "RESOLUTION");
        if (res == null) return -1;
        int x = res.indexOf('x');
        if (x < 0) return -1;
        try {
            return Integer.parseInt(res.substring(x + 1).trim());
        } catch (Exception ignored) {
            return -1;
        }
    }

    private static String extractAttr(String line, String name) {
        String key = name + "=\"";
        int i = line.indexOf(key);
        if (i < 0) {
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

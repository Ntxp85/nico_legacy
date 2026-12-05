package com.xp.nicoics;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Fetches comments from the nvcomment API (the same one the web player uses)
 * and converts them to danmaku items: vpos, text, position (scroll/ue/shita),
 * color and size from the comment commands.
 *
 * The standard request only returns a small sample (e.g. 780 of 5.6M comments
 * on sm9). fetchEx can additionally page backwards through the thread history
 * with additionals {res_from:-1000, when:<epoch>} — the same mechanism the
 * comment-zouryou extension uses for its "show all comments" feature — to
 * display comments the official player never loads. The server rejects that
 * paging for guest thread keys (INVALID_TOKEN), so it needs a login session.
 *
 * The paging implementation is based on comment-zouryou by tanbatu
 * (https://github.com/tanbatu/comment-zouryou), MIT License,
 * Copyright (c) 2022 tanbatu. See LICENSE-comment-zouryou.txt.
 */
public class Danmaku {

    public static class Comment {
        public int vposMs;
        public String body;
        public int pos; // 0 = scroll (naka), 1 = ue, 2 = shita
        public int color; // ARGB
        public float scale; // 1.0 = medium
        /** Comment art (コメント職人): multi-line / space-aligned /
         *  box-drawing text. Drawn monospaced with its lines and
         *  leading spaces intact, instead of the proportional
         *  single-line path that collapses it. */
        public boolean art;
        /** body split into lines (always at least one entry). */
        public String[] lines;
    }

    /** Characters typical of comment art: full-width space, box
     *  drawing, blocks and shading. */
    private static final String ART_CHARS =
            "　─━│┃┄┅┆┇┈┉┊┋┌┍┎┏┐┑┒┓└┕┖┗┘┙┚┛"
            + "├┝┞┟┠┡┢┣┤┥┦┧┨┩┪┫┬┭┮┯┰┱┲┳┴┵┶┷┸┹┺┻"
            + "┼┽┾┿╀╁╂╃╄╅╆╇╈╉╊╋╌╍╎╏═║╒╓╔╕╖╗╘╙╚╛╜╝"
            + "╞╟╠╡╢╣╤╥╦╧╨╩╪╫╬╭╮╯╰╱╲╳"
            + "█▉▊▋▌▍▎▏▐▓▒░■□▢▣▤▥▦▧▨▩▪▫▬▭▮▯▰▱"
            + "▲△▼▽◆◇◈◐◑◒◓◔◕◢◣◤◥";

    /** Art heuristic: a newline, a run of 3+ spaces (half- or
     *  full-width), or any box/block character. */
    public static boolean isArt(String body) {
        if (body == null) return false;
        if (body.indexOf('\n') >= 0) return true;
        if (body.contains("   ") || body.contains("　　　")) return true;
        for (int i = 0; i < body.length(); i++) {
            if (ART_CHARS.indexOf(body.charAt(i)) >= 0) return true;
        }
        return false;
    }

    public interface Progress {
        void onProgress(int totalFetched);
    }

    public static class Result {
        public ArrayList<Comment> list;
        public boolean loginRequired; // paging was rejected: guest thread key
        public int totalAvailable; // sum of the threads' commentCount
    }

    /** Hard cap so an old device is not buried in comments. */
    private static final int MAX_COMMENTS = 30000;

    private static final Map<String, Integer> COLORS = new HashMap<String, Integer>();
    static {
        COLORS.put("white", Integer.valueOf(0xFFFFFF));
        COLORS.put("black", Integer.valueOf(0x000000));
        COLORS.put("red", Integer.valueOf(0xFF0000));
        COLORS.put("blue", Integer.valueOf(0x0000FF));
        COLORS.put("green", Integer.valueOf(0x00FF00));
        COLORS.put("yellow", Integer.valueOf(0xFFFF00));
        COLORS.put("pink", Integer.valueOf(0xFF8080));
        COLORS.put("orange", Integer.valueOf(0xFFCC00));
        COLORS.put("cyan", Integer.valueOf(0x00FFFF));
        COLORS.put("purple", Integer.valueOf(0xC000FF));
    }

    public static ArrayList<Comment> fetch(WatchApi.NvInfo nv) throws IOException {
        return fetchEx(nv, 0, null).list;
    }

    /**
     * Standard fetch plus, when pages > 0, up to that many 1000-comment pages
     * of history per thread (the comment-zouryou mechanism).
     */
    public static Result fetchEx(WatchApi.NvInfo nv, int pages, Progress progress)
            throws IOException {
        JSONObject params;
        try {
            params = new JSONObject(nv.paramsJson);
        } catch (Exception e) {
            throw new IOException("コメント要求の生成に失敗しました");
        }
        Result result = new Result();
        ArrayList<Comment> out = new ArrayList<Comment>();
        Set<String> seen = new HashSet<String>();

        // 1) Standard request: all targets at once (what the official player loads).
        JSONObject root = postThreads(nv, nv.threadKey, params, new JSONObject());
        JSONObject data = root.optJSONObject("data");
        JSONArray threads = (data != null) ? data.optJSONArray("threads") : null;
        if (threads == null) {
            throw new IOException("コメントが取得できませんでした");
        }
        for (int t = 0; t < threads.length(); t++) {
            JSONObject thread = threads.optJSONObject(t);
            if (thread == null) continue;
            result.totalAvailable += thread.optInt("commentCount", 0);
            JSONArray comments = thread.optJSONArray("comments");
            if (comments != null) collect(comments, out, seen);
        }
        if (progress != null) progress.onProgress(out.size());

        // 2) History paging per target (needs a login thread key).
        if (pages > 0 && out.size() < MAX_COMMENTS) {
            JSONArray targets = params.optJSONArray("targets");
            String language = params.optString("language", "ja-jp");
            if (targets != null) {
                String threadKey = nv.threadKey;
                boolean refreshed = false;
                boolean stop = false;
                for (int t = 0; t < targets.length() && !stop; t++) {
                    JSONObject target = targets.optJSONObject(t);
                    if (target == null) continue;
                    long when = System.currentTimeMillis() / 1000L;
                    for (int p = 0; p < pages; p++) {
                        if (out.size() >= MAX_COMMENTS) { stop = true; break; }
                        JSONObject single = new JSONObject();
                        JSONObject additionals = new JSONObject();
                        try {
                            JSONArray ta = new JSONArray();
                            ta.put(target);
                            single.put("targets", ta);
                            single.put("language", language);
                            additionals.put("res_from", -1000);
                            additionals.put("when", when);
                        } catch (Exception e) {
                            stop = true;
                            break;
                        }
                        JSONObject page = postThreads(nv, threadKey, single, additionals);
                        JSONObject meta = page.optJSONObject("meta");
                        int status = (meta != null) ? meta.optInt("status", 200) : 200;
                        if (status != 200) {
                            String code = (meta != null) ? meta.optString("errorCode", "") : "";
                            if ("INVALID_TOKEN".equals(code)) {
                                result.loginRequired = true;
                                stop = true;
                                break;
                            }
                            if ("EXPIRED_TOKEN".equals(code) && !refreshed
                                    && nv.videoId != null) {
                                refreshed = true;
                                String nk = refreshThreadKey(nv.videoId);
                                if (nk != null) {
                                    threadKey = nk;
                                    p--; // retry this page with the new key
                                    continue;
                                }
                            }
                            break; // other errors: keep what we have for this thread
                        }
                        JSONObject pdata = page.optJSONObject("data");
                        JSONArray pthreads = (pdata != null) ? pdata.optJSONArray("threads") : null;
                        if (pthreads == null || pthreads.length() == 0) break;
                        JSONArray comments = pthreads.optJSONObject(0) != null
                                ? pthreads.optJSONObject(0).optJSONArray("comments") : null;
                        if (comments == null || comments.length() == 0) break;
                        JSONObject first = comments.optJSONObject(0);
                        collect(comments, out, seen);
                        if (progress != null) progress.onProgress(out.size());
                        if (first == null || first.optInt("no", 0) < 5) break; // thread start
                        long next = postedAtSec(first.optString("postedAt", ""));
                        if (next <= 0) break;
                        when = next;
                        try { Thread.sleep(250); } catch (InterruptedException ignored) {}
                    }
                }
            }
        }

        Collections.sort(out, new Comparator<Comment>() {
            @Override public int compare(Comment a, Comment b) {
                return (a.vposMs < b.vposMs) ? -1 : ((a.vposMs > b.vposMs) ? 1 : 0);
            }
        });
        result.list = out;
        return result;
    }

    private static JSONObject postThreads(WatchApi.NvInfo nv, String threadKey,
            JSONObject params, JSONObject additionals) throws IOException {
        JSONObject reqBody = new JSONObject();
        try {
            reqBody.put("params", params);
            reqBody.put("threadKey", threadKey);
            reqBody.put("additionals", additionals);
        } catch (Exception e) {
            throw new IOException("コメント要求の生成に失敗しました");
        }
        Map<String, String> h = new HashMap<String, String>();
        h.put("X-Frontend-ID", "6");
        h.put("X-Frontend-Version", "0");
        h.put("Content-Type", "application/json");
        GuestHttps.Response r = GuestHttps.post(nv.server + "/v1/threads", h,
                reqBody.toString().getBytes("UTF-8"));
        try {
            return new JSONObject(r.text());
        } catch (Exception e) {
            throw new IOException("コメント応答を解析できません (HTTP " + r.status + ")");
        }
    }

    /** New thread key for when the server reports EXPIRED_TOKEN. */
    private static String refreshThreadKey(String videoId) {
        try {
            Map<String, String> h = new HashMap<String, String>();
            h.put("X-Frontend-ID", "6");
            h.put("X-Frontend-Version", "0");
            GuestHttps.Response r = GuestHttps.get(
                    "https://nvapi.nicovideo.jp/v1/comment/keys/thread?videoId=" + videoId, h);
            JSONObject root = new JSONObject(r.text());
            JSONObject data = root.optJSONObject("data");
            String key = (data != null) ? data.optString("threadKey", "") : "";
            return (key.length() > 0) ? key : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** "2013-02-17T21:16:30+09:00" -> epoch seconds, or -1. */
    private static long postedAtSec(String s) {
        if (s == null || s.length() < 20) return -1;
        String t = s;
        int n = t.length();
        if (n > 3 && t.charAt(n - 3) == ':') {
            t = t.substring(0, n - 3) + t.substring(n - 2); // +09:00 -> +0900
        }
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US);
            Date d = f.parse(t);
            return (d != null) ? d.getTime() / 1000L : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private static void collect(JSONArray comments, ArrayList<Comment> out, Set<String> seen) {
        for (int i = 0; i < comments.length(); i++) {
            JSONObject c = comments.optJSONObject(i);
            if (c == null) continue;
            String id = c.optString("id", "");
            String key = (id.length() > 0) ? id
                    : ("n" + c.optInt("no", 0) + ":" + c.optInt("vposMs", 0));
            if (!seen.add(key)) continue;
            Comment dc = parseComment(c);
            if (dc != null) {
                out.add(dc);
                if (out.size() >= MAX_COMMENTS) return;
            }
        }
    }

    private static Comment parseComment(JSONObject c) {
        // NG-score filter (same idea as the official client's filter)
        if (c.optInt("score", 0) <= -10000) return null;
        // Keep newlines and leading spaces: comment art is aligned
        // with them, and the old replace('\n',' ') + trim() destroyed
        // it. Only an all-whitespace body is dropped (as before).
        String raw = c.optString("body", "")
                .replace("\r\n", "\n").replace('\r', '\n');
        if (raw.trim().length() == 0) return null;
        boolean art = isArt(raw);
        // Normal comments keep the old 100-char cap (measured on the
        // visible text); art gets room for its lines, capped by lines.
        String body = raw;
        int cap = art ? 1000 : 100;
        if (body.length() > cap) body = body.substring(0, cap);
        String[] lines = body.split("\n", -1);
        if (lines.length > 16) {
            String[] t = new String[16];
            System.arraycopy(lines, 0, t, 0, 16);
            lines = t;
        }
        Comment dc = new Comment();
        dc.vposMs = c.optInt("vposMs", 0);
        dc.body = body;
        dc.art = art;
        dc.lines = lines;
        dc.pos = 0;
        dc.color = 0xFFFFFFFF;
        dc.scale = 1.0f;
        JSONArray cmds = c.optJSONArray("commands");
        if (cmds != null) {
            for (int k = 0; k < cmds.length(); k++) {
                String cmd = cmds.optString(k, "").toLowerCase(Locale.US);
                if ("ue".equals(cmd)) dc.pos = 1;
                else if ("shita".equals(cmd)) dc.pos = 2;
                else if ("big".equals(cmd)) dc.scale = 1.35f;
                else if ("small".equals(cmd)) dc.scale = 0.65f;
                else if (cmd.startsWith("#") && cmd.length() == 7) {
                    try {
                        dc.color = 0xFF000000 | Integer.parseInt(cmd.substring(1), 16);
                    } catch (Exception ignored) {}
                } else {
                    Integer col = COLORS.get(cmd);
                    if (col != null) dc.color = 0xFF000000 | col.intValue();
                }
            }
        }
        return dc;
    }
}

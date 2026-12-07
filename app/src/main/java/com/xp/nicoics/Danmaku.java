package com.xp.nicoics;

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

import org.json.JSONArray;
import org.json.JSONObject;

/*
 * The comment paging implementation is based on comment-zouryou by tanbatu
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
    }

    public interface Progress {
        void onProgress(int totalFetched);
    }

    public static class Result {
        public ArrayList<Comment> list;
        public boolean loginRequired; // paging was rejected: guest thread key
        public int totalAvailable; // sum of the threads' commentCount
    }

    private static final int MAX_COMMENTS = 30000;

    private static final Map<String, Integer> COLORS = new HashMap<>();
    static {
        COLORS.put("white", 0xFFFFFF);
        COLORS.put("black", 0x000000);
        COLORS.put("red", 0xFF0000);
        COLORS.put("blue", 0x0000FF);
        COLORS.put("green", 0x00FF00);
        COLORS.put("yellow", 0xFFFF00);
        COLORS.put("pink", 0xFF8080);
        COLORS.put("orange", 0xFFCC00);
        COLORS.put("cyan", 0x00FFFF);
        COLORS.put("purple", 0xC000FF);
    }

    public static Result fetchEx(WatchApi.NvInfo nv, int pages, Progress progress) {
        JSONObject params;
        try {
            params = new JSONObject(nv.paramsJson);
        } catch (Exception ignored) {
            throw new WatchApi.Failure(Res.get(R.string.error_comment_request));
        }
        Result result = new Result();
        ArrayList<Comment> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        JSONObject root = postThreads(nv, nv.threadKey, params, new JSONObject());
        JSONObject data = root.optJSONObject("data");
        JSONArray threads = (data != null) ? data.optJSONArray("threads") : null;
        if (threads == null) {
            throw new WatchApi.Failure(Res.get(R.string.error_comment_fetch));
        }
        for (int t = 0; t < threads.length(); t++) {
            JSONObject thread = threads.optJSONObject(t);
            if (thread == null) continue;
            result.totalAvailable += thread.optInt("commentCount", 0);
            JSONArray comments = thread.optJSONArray("comments");
            if (comments != null) collect(comments, out, seen);
        }
        if (progress != null) progress.onProgress(out.size());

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
                        if (out.size() >= MAX_COMMENTS) {
                            stop = true;
                            break;
                        }
                        JSONObject single = new JSONObject();
                        JSONObject additionals = new JSONObject();
                        try {
                            JSONArray ta = new JSONArray();
                            ta.put(target);
                            single.put("targets", ta);
                            single.put("language", language);
                            additionals.put("res_from", -1000);
                            additionals.put("when", when);
                        } catch (Exception ignored) {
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
                                    p--;
                                    continue;
                                }
                            }
                            break;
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
                        if (first == null || first.optInt("no", 0) < 5) break;
                        long next = postedAtSec(first.optString("postedAt", ""));
                        if (next <= 0) break;
                        when = next;
                        try {
                            Thread.sleep(250);
                            } catch (InterruptedException ignored) {;
                        }
                    }
                }
            }
        }

        Collections.sort(out, new Comparator<Comment>() {
            @Override
            public int compare(Comment a, Comment b) {
                if (a.vposMs < b.vposMs) return -1;
                if (a.vposMs > b.vposMs) return 1;
                return 0;
            }
        });
        result.list = out;
        return result;
    }

    private static JSONObject postThreads(WatchApi.NvInfo nv, String threadKey, JSONObject params, JSONObject additionals) {
        JSONObject reqBody = new JSONObject();
        try {
            reqBody.put("params", params);
            reqBody.put("threadKey", threadKey);
            reqBody.put("additionals", additionals);
        } catch (Exception ignored) {
            throw new WatchApi.Failure(Res.get(R.string.error_comment_request));
        }
        Map<String, String> h = new HashMap<>();
        h.put("X-Frontend-ID", "6");
        h.put("X-Frontend-Version", "0");
        h.put("Content-Type", "application/json");
        GuestHttps.Response r;
        try {
            r = GuestHttps.post(nv.server + "/v1/threads", h, Chars.encode(reqBody.toString(), "UTF-8"));
        } catch (IOException e) {
            throw new WatchApi.Failure(Text.errorName(e));
        }
        try {
            return new JSONObject(r.text());
        } catch (Exception ignored) {
            throw new WatchApi.Failure(Res.get(R.string.error_comment_parse, r.status));
        }
    }

    private static String refreshThreadKey(String videoId) {
        try {
            Map<String, String> h = new HashMap<>();
            h.put("X-Frontend-ID", "6");
            h.put("X-Frontend-Version", "0");
            GuestHttps.Response r = GuestHttps.get("https://nvapi.nicovideo.jp/v1/comment/keys/thread" + "?videoId=" + videoId, h);
            JSONObject root = new JSONObject(r.text());
            JSONObject data = root.optJSONObject("data");
            String key = (data != null) ? data.optString("threadKey", "") : "";
            return (key.length() > 0) ? key : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static long postedAtSec(String s) {
        if (s == null || s.length() < 20) return -1;
        String t = s;
        int n = t.length();
        if (n > 3 && t.charAt(n - 3) == ':') {
            t = t.substring(0, n - 3) + t.substring(n - 2);
        }
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US);
            Date d = f.parse(t);
            return (d != null) ? d.getTime() / 1000L : -1;
        } catch (Exception ignored) {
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
        if (c.optInt("score", 0) <= -10000) return null;
        String body = c.optString("body", "").replace('\n', ' ').trim();
        if (body.length() == 0) return null;
        if (body.length() > 100) body = body.substring(0, 100);
        Comment dc = new Comment();
        dc.vposMs = c.optInt("vposMs", 0);
        dc.body = body;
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
                    if (col != null) dc.color = 0xFF000000 | col;
                }
            }
        }
        return dc;
    }
}

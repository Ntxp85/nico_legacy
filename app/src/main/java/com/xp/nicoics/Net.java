package com.xp.nicoics;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Xml;

import java.io.IOException;
import java.io.StringReader;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

public class Net {
    public static final int PAGE_SIZE = 30;

    public static final int FETCH_SIZE = 50;

    public static void init(Context ctx) {
        Res.init(ctx);
        if (GuestHttps.trustCheck == null) GuestHttps.trustCheck = new AndroidTrust(ctx);
        initCookies(ctx);
    }

    private static boolean cookiesLoaded = false;

    public static synchronized void initCookies(Context ctx) {
        if (cookiesLoaded) return;
        cookiesLoaded = true;
        SharedPreferences p = ctx.getSharedPreferences("nicoics", Context.MODE_PRIVATE);
        GuestHttps.importCookies(p.getString("cookies", ""));
    }

    public static synchronized void saveCookies(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences("nicoics", Context.MODE_PRIVATE);
        p.edit().putString("cookies", GuestHttps.exportCookies()).commit();
    }

    public static synchronized void clearLogin(Context ctx) {
        GuestHttps.clearCookies();
        WatchApi.forgetPremium();
        saveCookies(ctx);
    }

    public static String httpGet(String urlStr) {
        try {
            GuestHttps.Response r = GuestHttps.get(urlStr, Constants.USER_AGENT);
            if (r.status >= 400) {
                return null;
            }
            return new String(r.body, "UTF-8");
        } catch (Exception ignored) {
            return null;
        }
    }

    public static byte[] httpGetBytes(String urlStr) {
        try {
            GuestHttps.Response r = GuestHttps.get(urlStr, Constants.USER_AGENT);
            return (r.status >= 400) ? null : r.body;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static String searchUrl(String q, String sort, boolean tagMode) {
        return searchUrl(q, sort, tagMode, 0);
    }

    public static String searchUrl(String q, String sort, boolean tagMode, int offset) {
        String targets = tagMode ? "tagsExact" : "title,description,tags";
        StringBuilder u = new StringBuilder("https://snapshot.search.nicovideo.jp/api/v2/snapshot/video/contents/search" + "?q=")
                .append(Chars.encodeUrl(q))
                .append("&targets=").append(targets)
                .append("&fields=contentId,title,userId,viewCounter,commentCounter,mylistCounter,startTime,thumbnailUrl,lengthSeconds");
        if (sort == null || sort.length() == 0) sort = "-startTime";
        u.append("&_sort=").append(Chars.encodeUrl(sort));
        if (offset < 0) offset = 0;
        u.append("&_offset=").append(offset).append("&_limit=").append(FETCH_SIZE)
         .append("&_context=nicoics");
        return u.toString();
    }

    public static String rankingUrl() {
        return rankingUrl(0);
    }

    public static String rankingUrl(int offset) {
        java.util.Calendar cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Tokyo"));
        cal.add(java.util.Calendar.DAY_OF_YEAR, -7);
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'+09:00'");
        f.setTimeZone(java.util.TimeZone.getTimeZone("Asia/Tokyo"));
        String gte = f.format(cal.getTime());
        return "https://snapshot.search.nicovideo.jp/api/v2/snapshot/video/contents/search"
                + "?q=&targets=title"
                + "&fields=contentId,title,userId,viewCounter,commentCounter,mylistCounter,startTime,thumbnailUrl,lengthSeconds"
                + "&_sort=-viewCounter"
                + "&_offset=" + Math.max(0, offset)
                + "&_limit=" + FETCH_SIZE
                + "&_context=nicoics"
                + "&filters%5BstartTime%5D%5Bgte%5D=" + Chars.encodeUrl(gte);
    }

    public static String fetchRanking(int page, boolean keepPaid) {
        String html = httpGet("https://www.nicovideo.jp/ranking/genre");
        if (html == null) return null;
        try {
            JSONArray items = parseTeibanRanking(html);
            if (items == null) return null;
            JSONArray data = new JSONArray();
            int total = 0;
            int from = page * PAGE_SIZE;
            for (int i = 0; i < items.length(); i++) {
                JSONObject src = items.getJSONObject(i);
                if (!keepPaid && src.optString("id").startsWith("so")) continue;
                total++;
                if (total <= from || data.length() >= PAGE_SIZE) continue;
                JSONObject o = new JSONObject();
                o.put("contentId", src.optString("id"));
                o.put("title", src.optString("title"));
                o.put("startTime", src.optString("registeredAt"));
                JSONObject count = src.optJSONObject("count");
                if (count != null) {
                    o.put("viewCounter", count.optLong("view"));
                    o.put("commentCounter", count.optLong("comment"));
                    o.put("mylistCounter", count.optLong("mylist"));
                }
                JSONObject thumb = src.optJSONObject("thumbnail");
                if (thumb != null) o.put("thumbnailUrl", thumb.optString("url"));
                data.put(o);
            }
            JSONObject meta = new JSONObject();
            meta.put("totalCount", total);
            JSONObject root = new JSONObject();
            root.put("meta", meta);
            root.put("data", data);
            return root.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONArray parseTeibanRanking(String html) throws Exception {
        String decoded = Text.unescape(html);
        String key = "\"$getTeibanRanking\"";
        int at = decoded.indexOf(key);
        if (at < 0) return null;
        int open = decoded.indexOf('{', at);
        if (open < 0) return null;
        int depth = 0;
        int end = -1;
        boolean inString = false;
        boolean escaped = false;
        for (int i = open; i < decoded.length(); i++) {
            char c = decoded.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
                continue;
            }
            if (c == '"') inString = true;
            else if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) { end = i; break; }
            }
        }
        if (end < 0) return null;
        JSONObject root = new JSONObject(decoded.substring(open, end + 1));
        JSONObject dataObj = root.optJSONObject("data");
        return (dataObj != null) ? dataObj.optJSONArray("items") : null;
    }

    public static JSONObject fetchThumbInfo(String id) {
        try {
            return parseThumbInfo(id);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static JSONObject parseThumbInfo(String id) throws Exception {
        String xml = httpGet("https://ext.nicovideo.jp/api/getthumbinfo/" + id);
        if (xml == null) return null;
        JSONObject o = new JSONObject();
        XmlPullParser p = Xml.newPullParser();
        p.setInput(new StringReader(xml));
        String tag = null;
        StringBuilder tags = new StringBuilder();
        org.json.JSONArray tagList = new org.json.JSONArray();
        int ev = p.getEventType();
        boolean ok = false;
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                tag = p.getName();
                if ("nicovideo_thumb_response".equals(tag)) {
                    String st = p.getAttributeValue(null, "status");
                    ok = "ok".equals(st);
                }
            } else if (ev == XmlPullParser.TEXT && tag != null) {
                String t = p.getText().trim();
                if ("title".equals(tag)) o.put("title", t);
                else if ("description".equals(tag)) o.put("description", t);
                else if ("thumbnail_url".equals(tag)) o.put("thumbnailUrl", t);
                else if ("view_counter".equals(tag)) o.put("viewCounter", Long.parseLong(t));
                else if ("comment_num".equals(tag)) o.put("commentNum", Long.parseLong(t));
                else if ("mylist_counter".equals(tag)) o.put("mylistCounter", Long.parseLong(t));
                else if ("length".equals(tag)) o.put("length", t);
                else if ("first_retrieve".equals(tag)) o.put("startTime", t);
                else if ("tag".equals(tag)) {
                    if (tags.length() > 0) tags.append(" / ");
                    tags.append(t);
                    tagList.put(t);
                }
            } else if (ev == XmlPullParser.END_TAG) tag = null;
            ev = p.next();
        }
        if (!ok) throw new IOException("getthumbinfo status != ok (deleted/private video?)");
        o.put("tags", tags.toString());
        o.put("tagList", tagList);
        return o;
    }

    public static Bitmap fetchBitmap(String urlStr) {
        byte[] data = httpGetBytes(urlStr);
        if (data == null || data.length == 0) return null;
        return BitmapFactory.decodeByteArray(data, 0, data.length);
    }

    public static Bitmap fetchLargeBitmap(String urlStr) {
        if (urlStr == null || urlStr.length() == 0) return null;
        try {
            return fetchBitmap(urlStr + ".M");
        } catch (Exception ignored) {
            try {
                return fetchBitmap(urlStr + ".L");
            } catch (Exception ex) {
                return fetchBitmap(urlStr);
            }
        }
    }

}

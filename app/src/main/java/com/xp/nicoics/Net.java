package com.xp.nicoics;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Xml;

import java.io.StringReader;

import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

/**
 * Standalone networking for v0.2: all traffic goes through GuestHttps
 * (built-in TLS 1.2/1.3 stack) to niconico's guest (no-login) APIs.
 * No bridge, no platform SSLSocket.
 */
public class Net {
    public static final String UA = "NicoLegacy/0.5-beta (Android 1.5+; guest-api client)";
    public static final String UA_BROWSER = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    /** Initialize trust verification + restore persisted cookies. Call from every activity. */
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
        saveCookies(ctx);
    }

    public static String httpGet(String urlStr) throws Exception {
        GuestHttps.Response r = GuestHttps.get(urlStr, UA);
        if (r.status >= 400) throw new Exception("HTTP " + r.status + ": " + new String(r.body, "UTF-8"));
        return new String(r.body, "UTF-8");
    }

    public static byte[] httpGetBytes(String urlStr) throws Exception {
        GuestHttps.Response r = GuestHttps.get(urlStr, UA);
        if (r.status >= 400) throw new Exception("HTTP " + r.status);
        return r.body;
    }

    /**
     * Snapshot search with better precision controls:
     * - keyword mode searches title + description + tags (was title only)
     * - tag mode uses tagsExact for exact tag matches
     * - sort "" means the API's default relevance order; otherwise a _sort key
     */
    public static String searchUrl(String q, String sort, boolean tagMode) {
        String targets = tagMode ? "tagsExact" : "title,description,tags";
        StringBuilder u = new StringBuilder("https://snapshot.search.nicovideo.jp/api/v2/snapshot/video/contents/search" + "?q=")
                .append(Chars.encodeUrl(q))
                .append("&targets=").append(targets)
                .append("&fields=contentId,title,viewCounter,commentCounter,mylistCounter,startTime,thumbnailUrl,lengthSeconds");
        // The snapshot API requires _sort (400 QUERY_PARSE_ERROR when missing/empty).
        // Relevance is "-_score"; never omit it.
        if (sort == null || sort.length() == 0) sort = "-startTime";
        u.append("&_sort=").append(Chars.encodeUrl(sort));
        u.append("&_offset=0" + "&_limit=50" + "&_context=nicoics");
        return u.toString();
    }

    public static String rankingUrl() throws Exception {
        java.util.Calendar cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Tokyo"));
        cal.add(java.util.Calendar.DAY_OF_YEAR, -7);
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'+09:00'");
        f.setTimeZone(java.util.TimeZone.getTimeZone("Asia/Tokyo"));
        String gte = f.format(cal.getTime());
        return "https://snapshot.search.nicovideo.jp/api/v2/snapshot/video/contents/search" +
                "?q=" +
                "&targets=title" +
                "&fields=contentId,title,viewCounter,commentCounter,mylistCounter,startTime,thumbnailUrl,lengthSeconds" +
                "&_sort=-viewCounter" +
                "&_offset=0" +
                "&_limit=30" +
                "&_context=nicoics" +
                "&filters[startTime][gte]=" + Chars.encodeUrl(gte);
    }

    /** Guest API: getthumbinfo (no login). XML parsed into a flat JSON object. */
    public static JSONObject fetchThumbInfo(String id) throws Exception {
        String xml = httpGet("https://ext.nicovideo.jp/api/getthumbinfo/" + id);
        JSONObject o = new JSONObject();
        XmlPullParser p = Xml.newPullParser();
        p.setInput(new StringReader(xml));
        String tag = null;
        StringBuilder tags = new StringBuilder();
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
                else if ("tag".equals(tag)) { if (tags.length() > 0) tags.append(" / "); tags.append(t); }
            } else if (ev == XmlPullParser.END_TAG) tag = null;
            ev = p.next();
        }
        if (!ok) throw new Exception("getthumbinfo status != ok (deleted/private video?)");
        o.put("tags", tags.toString());
        return o;
    }

    public static Bitmap fetchBitmap(String urlStr) throws Exception {
        byte[] data = httpGetBytes(urlStr);
        return BitmapFactory.decodeByteArray(data, 0, data.length);
    }

    public static String fmtCount(long v) {
        if (v >= 10000) {
            return Res.get(R.string.count_ten_thousand,
                    (v / 10000) + "." + ((v % 10000) / 1000));
        }
        return String.valueOf(v);
    }

    public static String fmtLength(int sec) {
        return Res.get(R.string.video_length, sec / 60, sec % 60);
    }
}

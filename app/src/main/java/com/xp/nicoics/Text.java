package com.xp.nicoics;

final class Text {
    private Text() {
    }

    private static final String[][] ENTITIES = {
            {"&nbsp;", " "}, {"&amp;", "&"}, {"&lt;", "<"}, {"&gt;", ">"}, {"&quot;", "\""}, {"&apos;", "'"}, {"&#39;", "'"}, {"&#160;", " "}, };

    static String clean(String raw) {
        if (raw == null) return "";
        String s = raw;
        for (int pass = 0; pass < 5; pass++) {
            String next = decodeOnce(s);
            if (next.equals(s)) break;
            s = next;
        }
        s = replaceIgnoreCase(s, "<br>", "\n");
        s = replaceIgnoreCase(s, "<br/>", "\n");
        s = replaceIgnoreCase(s, "<br />", "\n");
        s = replaceIgnoreCase(s, "</p>", "\n");
        s = stripTags(s);
        s = breakBullets(s);
        return tidy(s);
    }

    private static String breakBullets(String s) {
        StringBuilder out = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\u3000' && c != '\u00a0') {
                out.append(c);
                continue;
            }
            int j = i;
            while (j < s.length() && (s.charAt(j) == '\u3000' || s.charAt(j) == '\u00a0')) j++;
            char before = (out.length() > 0) ? out.charAt(out.length() - 1) : 0;
            char after = (j < s.length()) ? s.charAt(j) : 0;
            if (isSectionBreak(before, s, j, after)) {
                out.append('\n');
            } else {
                out.append('\u3000');
            }
            i = j - 1;
        }
        String r = out.toString();
        r = r.replace("\u3002\u30fb", "\u3002\n\u30fb");
        r = r.replace("\uff01\u30fb", "\uff01\n\u30fb");
        r = r.replace("\uff1f\u30fb", "\uff1f\n\u30fb");
        return r;
    }

    private static boolean isSectionBreak(char before, String s, int from, char after) {
        if (after == '\u30fb') return true;
        if (before == '\u3002' || before == '\uff01' || before == '\uff1f') return true;
        return startsWithLabel(s, from);
    }

    private static boolean startsWithLabel(String s, int from) {
        int limit = Math.min(s.length(), from + 12);
        for (int k = from; k < limit; k++) {
            char c = s.charAt(k);
            if (c == '\uff1a') return k > from;
            if (c == ':') return k > from;
            if (c == '\u3000' || c == '\u00a0' || c == '\n') return false;
        }
        return false;
    }

    static String unescape(String raw) {
        if (raw == null) return "";
        String s = raw;
        for (int pass = 0; pass < 5; pass++) {
            String next = decodeOnce(s);
            if (next.equals(s)) break;
            s = next;
        }
        return s;
    }

    private static String decodeOnce(String s) {
        String out = s;
        for (int i = 0; i < ENTITIES.length; i++) {
            out = out.replace(ENTITIES[i][0], ENTITIES[i][1]);
        }
        return out;
    }

    private static String stripTags(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '<') {
                char nxt = (i + 1 < s.length()) ? s.charAt(i + 1) : 0;
                if (Character.isLetter(nxt) || nxt == '/' || nxt == '!') {
                    int close = s.indexOf('>', i);
                    if (close > i) {
                        i = close;
                        continue;
                    }
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    private static String tidy(String s) {
        String[] lines = s.split("\n", -1);
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < lines.length; i++) {
            String line = trimEnd(lines[i]);
            if (i > 0) out.append('\n');
            out.append(line);
        }
        String result = out.toString();
        int start = 0;
        while (start < result.length() && result.charAt(start) == '\n') start++;
        int end = result.length();
        while (end > start && result.charAt(end - 1) == '\n') end--;
        return result.substring(start, end);
    }

    private static String trimEnd(String line) {
        int end = line.length();
        while (end > 0) {
            char c = line.charAt(end - 1);
            if (c == ' ' || c == '\u3000' || c == '\u00a0' || c == '\t') end--;
            else break;
        }
        return line.substring(0, end);
    }

    static String replaceIgnoreCase(String s, String target, String replacement) {
        if (s == null || target.length() == 0) return s;
        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            if (i + target.length() <= s.length()
                    && s.regionMatches(true, i, target, 0, target.length())) {
                out.append(replacement);
                i += target.length();
            } else {
                out.append(s.charAt(i));
                i++;
            }
        }
        return out.toString();
    }

    static String errorName(Throwable t) {
        if (t == null) return "";
        String type = t.getClass().getName();
        int dot = type.lastIndexOf('.');
        if (dot >= 0) type = type.substring(dot + 1);

        String message = t.getMessage();
        if (message == null) message = "";
        message = message.trim();

        return (message.length() == 0) ? type : (type + ": " + message);
    }

    static String group(long v) {
        return group(String.valueOf(v));
    }

    static String group(String digits) {
        if (digits == null || digits.length() == 0) return "";
        boolean negative = digits.charAt(0) == '-';
        int start = negative ? 1 : 0;
        int len = digits.length() - start;
        if (len <= 3) return digits;
        StringBuilder out = new StringBuilder(digits.length() + len / 3 + 1);
        if (negative) out.append('-');
        int lead = len % 3;
        if (lead == 0) lead = 3;
        for (int i = 0; i < len; i++) {
            if (i > 0 && (i - lead) % 3 == 0) out.append(',');
            out.append(digits.charAt(start + i));
        }
        return out.toString();
    }

    static String formatPosted(String iso) {
        if (iso == null) return "";
        String s = iso.trim();
        if (s.length() < 16) return s;
        String date = s.substring(0, 10);
        String time = s.substring(11, 16);
        if (date.length() != 10 || time.length() != 5) return s;
        return date.replace('-', '/') + " " + time;
    }

    static String extractCookieValue(String text, String name) {
        if (text == null) return null;
        int i = 0;
        while (true) {
            int idx = text.indexOf(name + "=", i);
            if (idx < 0) break;
            if (idx == 0 || !isNameChar(text.charAt(idx - 1))) {
                int start = idx + name.length() + 1;
                int end = start;
                while (end < text.length()) {
                    char c = text.charAt(end);
                    if (c == ';' || c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '"') break;
                    end++;
                }
                if (end > start) return text.substring(start, end);
            }
            i = idx + 1;
        }
        if ("user_session".equals(name) && text.indexOf('=') < 0 && text.indexOf(';') < 0) {
            String v = text.replace("\"", "").trim();
            return (v.length() > 0) ? v : null;
        }
        return null;
    }

    private static boolean isNameChar(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z') || c == '_' || c == '-';
    }
}

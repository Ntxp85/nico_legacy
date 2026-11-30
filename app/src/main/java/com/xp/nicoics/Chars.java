package com.xp.nicoics;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;

/**
 * Charset helpers for Android 1.5 (API 3).
 *
 * java.nio.charset.StandardCharsets (API 19) and the Charset overloads of
 * String.getBytes / new String / URLEncoder.encode (API 33) are not available
 * there, so the charset-name overloads are used instead. They throw
 * UnsupportedEncodingException, which cannot happen for the encodings below
 * and is therefore wrapped.
 */
final class Chars {

    private Chars() {
    }

    static byte[] encode(String value, String charset) {
        try {
            return value.getBytes(charset);
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    static String decode(byte[] data, String charset) {
        try {
            return new String(data, charset);
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    static String decode(byte[] data, int offset, int length, String charset) {
        try {
            return new String(data, offset, length, charset);
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    static String encodeUrl(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }
}

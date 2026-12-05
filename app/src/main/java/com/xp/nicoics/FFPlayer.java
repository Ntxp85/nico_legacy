package com.xp.nicoics;

import java.nio.ByteBuffer;

/** JNI wrapper for the experimental FFmpeg software decoder (libffplayer). */
public class FFPlayer {
    static {
        // Order matters on old Android linkers: dependencies first.
        System.loadLibrary("avutil");
        System.loadLibrary("swresample");
        System.loadLibrary("swscale");
        System.loadLibrary("avcodec");
        System.loadLibrary("avformat");
        System.loadLibrary("ffplayer");
    }

    /** marker: while this file exists, EOF means "download still running,
     *  wait for more data" (tail-follow streaming). null for plain files.
     *  light: 1 = light decode (frame/loop-filter skipping). */
    public static native long nativeOpen(String path, String marker, int light);
    /** [width, height, durationMs, audioRate, audioChannels, hasVideo, hasAudio, lowres] */
    public static native int[] nativeInfo(long handle);
    /** pts(ms) of the next frame, -1 = not ready yet, -2 = end of stream. */
    public static native long nativeNextFramePts(long handle);
    /** Convert the held frame into dst (RGB565 direct buffer, w*h*2 bytes). */
    public static native boolean nativeCommitFrame(long handle, ByteBuffer dst);
    /** PCM s16 stereo into buf; returns bytes, 0 = not yet, -1 = end. */
    public static native int nativeReadAudio(long handle, byte[] buf, int len);
    public static native void nativeClose(long handle);
}

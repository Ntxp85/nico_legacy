package com.xp.nicoics;

/**
 * Shared playback position between FFPlayerActivity (producer of the
 * position) and PlayerEngine (consumer). The engine throttles its
 * segment downloads while a player is active so the single-core CPU
 * is not split between bulk downloading (TLS + AES + parsing) and
 * software video decoding during the critical first seconds.
 *
 * Failsafe: if the position has not been updated for 15 s the player
 * is considered gone and downloads run at full speed again.
 */
public class PlayClock {
    public static volatile boolean active = false;
    public static volatile long positionMs = 0;
    public static volatile long updatedAtMs = 0;

    public static void start() {
        positionMs = 0;
        updatedAtMs = System.currentTimeMillis();
        active = true;
    }

    public static void update(long posMs) {
        positionMs = posMs;
        updatedAtMs = System.currentTimeMillis();
    }

    public static void stop() {
        active = false;
    }

    public static boolean isActiveFresh() {
        return active && (System.currentTimeMillis() - updatedAtMs < 15000);
    }
}

package com.spw.animated.album.art;

/** Playback speed affects video presentation only, not audio or loop holds. */
public final class VideoSpeed {
    private VideoSpeed() {}
    public static double normalize(double speed) {
        return Double.isFinite(speed) && speed >= 0.5 && speed <= 2.0 ? speed : 1.0;
    }
    public static double parse(String value) {
        if (value == null) return 1.0;
        try {
            String text = value.strip().toLowerCase(java.util.Locale.ROOT);
            if (text.endsWith("x") || text.endsWith("×")) text = text.substring(0, text.length()-1).strip();
            return normalize(Double.parseDouble(text));
        } catch (NumberFormatException ignored) { return 1.0; }
    }
    public static long intervalNanos(int fps, double speed) {
        return Math.round(1_000_000_000.0 / fps / normalize(speed));
    }
}

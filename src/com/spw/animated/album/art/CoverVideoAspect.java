package com.spw.animated.album.art;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Publish a complete square MP4 while keeping the source video untouched. */
final class CoverVideoAspect {
    static final String SETTING = "force_square_video";
    private static final int SIZE = 512;
    // Compute dimensions using display aspect ratio, including anamorphic input.
    // reset_sar is unavailable on FFmpeg 7.1 and earlier builds.
    static final String SQUARE = "scale=w='max(512,ceil(512*dar/2)*2)':h='max(512,ceil(512/dar/2)*2)'"
        + ":flags=lanczos,setsar=1,crop=512:512";
    static final String FIT = "scale=w='max(2,min(512,trunc(512*dar/2)*2))':h='max(2,min(512,trunc(512/dar/2)*2))'"
        + ":flags=lanczos,setsar=1,format=bgra,pad=512:512:(ow-iw)/2:(oh-ih)/2:color=black@0";
    private static final Pattern FRAME = Pattern.compile("sar:(\\d+)/(\\d+)\\s+s:(\\d+)x(\\d+)");

    record Source(Path path, long bytes, java.nio.file.attribute.FileTime modified) {
        static Source read(Path video) throws IOException {
            Path path = video.toRealPath();
            var attributes = Files.readAttributes(path, BasicFileAttributes.class);
            return new Source(path, attributes.size(), attributes.lastModifiedTime());
        }

        String cacheName() {
            String identity = path + "\n" + bytes + "\n" + modified;
            try {
                return "square-v1-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(identity.getBytes(StandardCharsets.UTF_8))) + ".mp4";
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }

    static Path forAmll(Path ffmpeg, Path cache, Source source) throws IOException, InterruptedException {
        Files.createDirectories(cache);
        Path square = cache.resolve(source.cacheName());
        if (Files.isRegularFile(square) && Files.size(square) > 32) return square;
        Path probe = Files.createTempFile(cache, "aspect-", ".log");
        try {
            run(ffmpeg, List.of("-loglevel", "info", "-i", source.path().toString(),
                "-map", "0:v:0", "-vf", "showinfo", "-frames:v", "1", "-an", "-f", "null", "-"), probe, 20);
            var dimensions = FRAME.matcher(Files.readString(probe, StandardCharsets.UTF_8));
            if (dimensions.find() && dimensions.group(1).equals(dimensions.group(2))
                    && dimensions.group(3).equals(dimensions.group(4))) return source.path();
        } finally {
            Files.deleteIfExists(probe);
        }
        Path pending = Files.createTempFile(cache, "square-", ".mp4");
        try {
            run(ffmpeg, List.of("-loglevel", "error", "-y", "-i", source.path().toString(),
                "-map", "0:v:0", "-an", "-sn", "-dn", "-vf", SQUARE, "-c:v", "libx264",
                "-preset", "fast", "-crf", "19", "-pix_fmt", "yuv420p", "-threads", "2",
                "-movflags", "+faststart", pending.toString()), null, 120);
            if (!source.equals(Source.read(source.path()))) throw new IOException("Cover changed while preparing a square video");
            try {
                Files.move(pending, square, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(pending, square, StandardCopyOption.REPLACE_EXISTING);
            }
            return square;
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static void run(Path ffmpeg, List<String> arguments, Path log, int timeout)
            throws IOException, InterruptedException {
        var command = new java.util.ArrayList<>(List.of(ffmpeg.toString(), "-hide_banner", "-nostdin", "-filter_threads", "1"));
        command.addAll(arguments);
        Process child = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(log == null ? ProcessBuilder.Redirect.DISCARD : ProcessBuilder.Redirect.to(log.toFile())).start();
        try {
            if (!child.waitFor(timeout, TimeUnit.SECONDS)) throw new IOException("FFmpeg cover preparation timed out");
            if (child.exitValue() != 0) throw new IOException("FFmpeg cover preparation failed with exit code " + child.exitValue());
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}

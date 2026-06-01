package com.vidstream.api.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.file.*;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class TranscodeService {

    // Hard ceiling on a single transcode. A corrupt or pathological input can make FFmpeg
    // hang indefinitely; with prefetch=1 that would wedge the worker permanently. On timeout
    // we kill the process and fail the job so it can retry / dead-letter.
    private static final long FFMPEG_TIMEOUT_MINUTES = 30;

    private final StorageService storage;

    public TranscodeService(StorageService storage) {
        this.storage = storage;
    }

    /**
     * Downloads the raw upload from MinIO, transcodes to HLS (360p + 720p),
     * uploads all output files back to MinIO, and returns the master playlist path.
     */
    public String transcode(UUID videoId, String originalPath) {
        Path workDir = null;
        try {
            workDir = Files.createTempDirectory("transcode-" + videoId);
            Path inputFile = workDir.resolve("input.mp4");

            log.info("[{}] Downloading source file", videoId);
            storage.downloadToFile(originalPath, inputFile);

            log.info("[{}] Starting FFmpeg", videoId);
            runFfmpeg(videoId, inputFile, workDir);

            writeMasterPlaylist(workDir);

            String hlsBase = "hls/" + videoId + "/";
            log.info("[{}] Uploading HLS files to MinIO", videoId);
            uploadHlsFiles(workDir, inputFile, hlsBase);

            return hlsBase + "master.m3u8";

        } catch (IOException | InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Transcoding failed for video " + videoId, e);
        } finally {
            deleteSilently(workDir);
        }
    }

    private void runFfmpeg(UUID videoId, Path inputFile, Path workDir)
            throws IOException, InterruptedException {

        // Single-pass multi-output: split the video stream into two, scale each independently.
        // The "0:a?" maps audio if present, skips silently if the video has no audio track.
        List<String> command = List.of(
            "ffmpeg", "-y", "-i", inputFile.toString(),
            "-filter_complex",
                "[0:v]split=2[v360][v720];" +
                "[v360]scale=640:360[s360];" +
                "[v720]scale=1280:720[s720]",

            // 720p stream
            "-map", "[s720]", "-map", "0:a?",
            "-c:v", "libx264", "-preset", "fast", "-crf", "23",
            "-c:a", "aac", "-b:a", "128k",
            "-hls_time", "6",
            "-hls_playlist_type", "vod",
            "-hls_segment_filename", "720p_%03d.ts",
            "720p.m3u8",

            // 360p stream
            "-map", "[s360]", "-map", "0:a?",
            "-c:v", "libx264", "-preset", "fast", "-crf", "28",
            "-c:a", "aac", "-b:a", "96k",
            "-hls_time", "6",
            "-hls_playlist_type", "vod",
            "-hls_segment_filename", "360p_%03d.ts",
            "360p.m3u8"
        );

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workDir.toFile());    // FFmpeg writes output files relative to this dir
        Process process = pb.start();

        // --- Failure mode 1: stream draining ---
        // FFmpeg writes continuously to stderr (progress, codec info).
        // If we don't drain it, the 64KB OS buffer fills, FFmpeg blocks, and we deadlock.
        StringBuilder stderr = new StringBuilder();
        Thread stderrDrainer = new Thread(() -> {
            try (var reader = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    stderr.append(line).append('\n');
                }
            } catch (IOException e) {
                log.warn("[{}] stderr drain interrupted", videoId);
            }
        }, "ffmpeg-stderr-" + videoId);

        // FFmpeg doesn't use stdout for HLS output, but we must drain it anyway.
        Thread stdoutDrainer = new Thread(() -> {
            try { process.getInputStream().transferTo(OutputStream.nullOutputStream()); }
            catch (IOException ignored) {}
        }, "ffmpeg-stdout-" + videoId);

        // --- Failure mode 2: orphan process on JVM crash ---
        // If the JVM is killed (OOM, SIGKILL), this hook fires and kills FFmpeg too.
        Thread shutdownHook = new Thread(process::destroyForcibly, "ffmpeg-shutdown-" + videoId);
        Runtime.getRuntime().addShutdownHook(shutdownHook);

        stderrDrainer.start();
        stdoutDrainer.start();

        // --- Failure mode 4: a process that never exits ---
        boolean finished = process.waitFor(FFMPEG_TIMEOUT_MINUTES, TimeUnit.MINUTES);
        if (!finished) {
            process.destroyForcibly();
            process.waitFor();                       // reap the killed process
            stderrDrainer.join();
            stdoutDrainer.join();
            removeHook(shutdownHook);
            log.error("[{}] FFmpeg exceeded {} min timeout — killed", videoId, FFMPEG_TIMEOUT_MINUTES);
            throw new RuntimeException("FFmpeg timed out after " + FFMPEG_TIMEOUT_MINUTES + " minutes");
        }

        int exitCode = process.exitValue();
        stderrDrainer.join();
        stdoutDrainer.join();
        removeHook(shutdownHook);

        // --- Failure mode 3: non-zero exit ---
        if (exitCode != 0) {
            log.error("[{}] FFmpeg failed (exit {}):\n{}", videoId, exitCode, stderr);
            throw new RuntimeException("FFmpeg exited with code " + exitCode);
        }

        log.info("[{}] FFmpeg completed successfully", videoId);
    }

    private void removeHook(Thread shutdownHook) {
        try { Runtime.getRuntime().removeShutdownHook(shutdownHook); }
        catch (IllegalStateException ignored) {}   // JVM already shutting down — that's fine
    }

    private void writeMasterPlaylist(Path workDir) throws IOException {
        // HLS.js reads this file first. BANDWIDTH values are used for quality selection.
        // These match our encoding targets: 720p at ~2.8Mbps, 360p at ~800Kbps.
        String content = """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1280x720
                720p.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
                360p.m3u8
                """;
        Files.writeString(workDir.resolve("master.m3u8"), content);
    }

    private void uploadHlsFiles(Path workDir, Path inputFile, String hlsBase) throws IOException {
        try (var files = Files.walk(workDir)) {
            files.filter(Files::isRegularFile)
                 .filter(f -> !f.equals(inputFile))    // skip the source file
                 .forEach(file -> {
                     String objectPath  = hlsBase + workDir.relativize(file);
                     String contentType = file.toString().endsWith(".m3u8")
                             ? "application/vnd.apple.mpegurl"
                             : "video/mp2t";
                     storage.uploadFile(objectPath, file, contentType);
                     log.debug("[{}] Uploaded {}", hlsBase, objectPath);
                 });
        }
    }

    private void deleteSilently(Path dir) {
        if (dir == null) return;
        try (var files = Files.walk(dir)) {
            files.sorted(Comparator.reverseOrder())
                 .map(Path::toFile)
                 .forEach(File::delete);
        } catch (IOException ignored) {}
    }
}

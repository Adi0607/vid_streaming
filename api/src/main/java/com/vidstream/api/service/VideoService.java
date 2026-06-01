package com.vidstream.api.service;

import com.vidstream.api.config.RabbitConfig;
import com.vidstream.api.dto.VideoResponse;
import com.vidstream.api.dto.VideoUploadResponse;
import com.vidstream.api.messaging.TranscodeMessage;
import com.vidstream.api.model.Video;
import com.vidstream.api.model.VideoStatus;
import com.vidstream.api.repository.VideoRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
public class VideoService {

    private final VideoRepository videos;
    private final StorageService  storage;
    private final RabbitTemplate  rabbit;

    // TranscodeService is no longer injected here — workers own transcoding now.
    public VideoService(VideoRepository videos, StorageService storage, RabbitTemplate rabbit) {
        this.videos  = videos;
        this.storage = storage;
        this.rabbit  = rabbit;
    }

    // Accept only container formats FFmpeg can reliably demux for our HLS pipeline.
    private static final Set<String> ALLOWED_EXTENSIONS =
            Set.of("mp4", "mov", "mkv", "webm", "avi", "m4v");

    public VideoUploadResponse upload(String title, MultipartFile file) throws IOException {
        // --- Input validation: fail fast with 400 instead of wasting a queue cycle ---
        if (title == null || title.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Title must not be blank");
        }
        if (file == null || file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "File must not be empty");
        }
        String extension = extensionOf(file.getOriginalFilename());
        if (!ALLOWED_EXTENSIONS.contains(extension)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unsupported file type. Allowed: " + ALLOWED_EXTENSIONS);
        }

        // tx 1: create DB record to get a stable ID
        Video video = new Video();
        video.setTitle(title.strip());
        videos.save(video);

        // Store raw upload in MinIO. The object key is fully derived from the trusted UUID
        // plus a validated extension — the user-supplied filename never reaches the key.
        String originalPath = "originals/" + video.getId() + "/original." + extension;
        storage.upload(originalPath, file.getInputStream(), file.getSize(),
                file.getContentType() != null ? file.getContentType() : "application/octet-stream");

        video.setOriginalPath(originalPath);
        videos.save(video);  // tx 2: persist the storage path (status stays PENDING)

        // Publish message to RabbitMQ — returns immediately.
        // The worker will pick this up asynchronously and run FFmpeg.
        rabbit.convertAndSend(
                RabbitConfig.EXCHANGE,
                RabbitConfig.TRANSCODE_KEY,
                new TranscodeMessage(video.getId(), originalPath)
        );

        log.info("[{}] Queued for transcoding", video.getId());
        return new VideoUploadResponse(video.getId(), video.getStatus().name(), null);
        // hlsUrl is null — video isn't ready yet. Client polls GET /api/videos/{id}.
    }

    // @Cacheable with `unless`: cache ONLY terminal states (READY).
    // PENDING/PROCESSING/FAILED are transient — caching them for 5 minutes would hide
    // live status transitions from a polling client. READY is immutable once set, so it
    // is safe to cache and is exactly the hot path we want to keep off Postgres.
    @Cacheable(value = "video-status", key = "#id.toString()",
               unless = "#result.status() != 'READY'")
    public VideoResponse getVideo(UUID id) {
        Video video = videos.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Video not found"));
        String hlsUrl = video.getHlsPath() != null ? storage.publicUrl(video.getHlsPath()) : null;
        return new VideoResponse(video.getId(), video.getTitle(), video.getStatus().name(), hlsUrl);
    }

    /** Lower-cased extension without the dot, or empty string if none. */
    private String extensionOf(String filename) {
        if (filename == null) return "";
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) return "";
        return filename.substring(dot + 1).toLowerCase();
    }
}

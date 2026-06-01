package com.vidstream.api.messaging;

import com.vidstream.api.config.RabbitConfig;
import com.vidstream.api.model.VideoStatus;
import com.vidstream.api.repository.VideoRepository;
import com.vidstream.api.service.TranscodeService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@Profile("worker")   // only instantiated when SPRING_PROFILES_ACTIVE=worker
public class TranscodeWorker {

    private final VideoRepository  videos;
    private final TranscodeService transcoder;

    public TranscodeWorker(VideoRepository videos, TranscodeService transcoder) {
        this.videos     = videos;
        this.transcoder = transcoder;
    }

    /**
     * Retry/back-off and DLQ routing are owned entirely by the broker (see RabbitConfig's
     * retry interceptor + RepublishMessageRecoverer). This method's only job is:
     *   success  → mark READY (and evict the status cache so the next poll is fresh)
     *   failure  → record the attempt for observability and rethrow, letting the broker retry.
     * The terminal DEAD decision is made by {@link DeadLetterListener} when the broker has
     * exhausted retries and the message lands in the DLQ — that is the single place that
     * actually knows "all retries are used up".
     */
    @RabbitListener(queues = RabbitConfig.TRANSCODE_QUEUE)
    @CacheEvict(value = "video-status", key = "#message.videoId().toString()")
    public void processJob(TranscodeMessage message) {
        var videoId = message.videoId();
        log.info("[{}] Worker picked up transcode job", videoId);

        var video = videos.findById(videoId).orElseThrow(
                () -> new IllegalStateException("Video not found: " + videoId));

        video.setStatus(VideoStatus.PROCESSING);
        videos.save(video);

        try {
            String hlsPath = transcoder.transcode(videoId, message.originalPath());
            video.setHlsPath(hlsPath);
            video.setStatus(VideoStatus.READY);
            videos.save(video);
            log.info("[{}] Transcoding complete", videoId);
        } catch (Exception e) {
            video.setRetryCount(video.getRetryCount() + 1);   // informational counter
            video.setStatus(VideoStatus.FAILED);
            videos.save(video);
            log.warn("[{}] Transcode attempt failed (count={}); broker will retry or dead-letter",
                    videoId, video.getRetryCount(), e);
            throw new RuntimeException("Transcoding failed for " + videoId, e);
        }
    }
}

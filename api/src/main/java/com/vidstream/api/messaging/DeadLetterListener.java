package com.vidstream.api.messaging;

import com.vidstream.api.config.RabbitConfig;
import com.vidstream.api.model.VideoStatus;
import com.vidstream.api.repository.VideoRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/**
 * Consumes the dead-letter queue. A message reaches here only after the broker has
 * exhausted all retries for it, so this is the one place that can authoritatively mark
 * a video DEAD. Keeping this separate from the happy-path worker means the worker never
 * has to guess whether a given failure is "the last one".
 *
 * In production this is also the natural place to alert (PagerDuty, Slack) or to persist
 * the failure reason for an admin retry tool.
 */
@Slf4j
@Service
@Profile("worker")
public class DeadLetterListener {

    private final VideoRepository videos;

    public DeadLetterListener(VideoRepository videos) {
        this.videos = videos;
    }

    @RabbitListener(queues = RabbitConfig.DLQ_QUEUE)
    @CacheEvict(value = "video-status", key = "#message.videoId().toString()")
    public void handleDeadLetter(TranscodeMessage message) {
        var videoId = message.videoId();
        videos.findById(videoId).ifPresentOrElse(video -> {
            video.setStatus(VideoStatus.DEAD);
            videos.save(video);
            log.error("[{}] Transcoding permanently failed after all retries — marked DEAD", videoId);
        }, () -> log.error("[{}] Dead-lettered job references a missing video", videoId));
    }
}

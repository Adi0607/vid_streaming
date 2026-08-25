package com.vidstream.api.controller;

import com.vidstream.api.dto.VideoResponse;
import com.vidstream.api.dto.VideoUploadResponse;
import com.vidstream.api.service.VideoService;
import org.springframework.http.MediaType;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.UUID;

@Profile("api")   // worker runs no API surface — only Actuator
@RestController
@RequestMapping("/api/videos")
public class VideoController {

    private final VideoService videoService;

    public VideoController(VideoService videoService) {
        this.videoService = videoService;
    }

    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<VideoUploadResponse> upload(
            @RequestParam String title,
            @RequestParam MultipartFile file) throws IOException {
        return ResponseEntity.ok(videoService.upload(title, file));
    }

    @GetMapping("/{id}")
    public ResponseEntity<VideoResponse> getVideo(@PathVariable UUID id) {
        return ResponseEntity.ok(videoService.getVideo(id));
    }
}

package com.vidstream.api.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "videos")
@Getter @Setter @NoArgsConstructor
public class Video {

    @Id
    private UUID id;

    @Column(nullable = false)
    private String title;

    // EnumType.STRING stores "PENDING"/"READY"/etc. as text.
    // EnumType.ORDINAL (the default) stores 0/1/2 — breaks if you ever reorder the enum.
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private VideoStatus status = VideoStatus.PENDING;   // valid from construction, not just post-persist

    private String originalPath;   // MinIO path: "originals/{id}/original.mp4"
    private String hlsPath;        // MinIO path: "hls/{id}/master.m3u8"

    @Column(nullable = false)
    private int retryCount = 0;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    @PrePersist
    void prePersist() {
        id        = UUID.randomUUID();
        status    = VideoStatus.PENDING;
        createdAt = updatedAt = Instant.now();
    }

    @PreUpdate
    void preUpdate() {
        updatedAt = Instant.now();
    }
}

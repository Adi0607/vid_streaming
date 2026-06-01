package com.vidstream.api.repository;

import com.vidstream.api.model.Video;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface VideoRepository extends JpaRepository<Video, UUID> {
    // Spring Data generates all standard CRUD methods automatically.
    // Custom queries go here when we need them (Stage 2+).
}

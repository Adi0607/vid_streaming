package com.vidstream.api.dto;

import java.util.UUID;

public record VideoUploadResponse(UUID id, String status, String hlsUrl) {}

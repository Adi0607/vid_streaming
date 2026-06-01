package com.vidstream.api.dto;

import java.util.UUID;

public record VideoResponse(UUID id, String title, String status, String hlsUrl) {}

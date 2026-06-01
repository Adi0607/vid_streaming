package com.vidstream.api.messaging;

import java.util.UUID;

// Serialized to JSON when published to RabbitMQ, deserialized back in the worker.
// Jackson needs a no-arg constructor to deserialize — records provide it automatically.
public record TranscodeMessage(UUID videoId, String originalPath) {}

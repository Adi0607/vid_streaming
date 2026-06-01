package com.vidstream.api.service;

import com.vidstream.api.repository.VideoRepository;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for upload input validation. Dependencies are mocked, so these run without
 * Postgres/MinIO/RabbitMQ. They assert we fail fast with 400 BEFORE any side effects, so
 * bad input never reaches the queue, storage, or the database.
 */
class VideoServiceValidationTest {

    private final VideoRepository videos  = mock(VideoRepository.class);
    private final StorageService  storage = mock(StorageService.class);
    private final RabbitTemplate  rabbit  = mock(RabbitTemplate.class);
    private final VideoService    service = new VideoService(videos, storage, rabbit);

    private MockMultipartFile mp4(byte[] content) {
        return new MockMultipartFile("file", "clip.mp4", "video/mp4", content);
    }

    @Test
    void blankTitleIsRejected() {
        var ex = assertThrows(ResponseStatusException.class,
                () -> service.upload("   ", mp4(new byte[]{1, 2, 3})));
        assertTrue(ex.getMessage().contains("Title"));
        verifyNoInteractions(videos, storage, rabbit);
    }

    @Test
    void emptyFileIsRejected() {
        assertThrows(ResponseStatusException.class,
                () -> service.upload("My Video", mp4(new byte[]{})));
        verifyNoInteractions(videos, storage, rabbit);
    }

    @Test
    void disallowedExtensionIsRejected() {
        var bad = new MockMultipartFile("file", "malware.exe",
                "application/octet-stream", new byte[]{1, 2, 3});
        assertThrows(ResponseStatusException.class,
                () -> service.upload("My Video", bad));
        verifyNoInteractions(videos, storage, rabbit);
    }

    @Test
    void validUploadIsAccepted() throws Exception {
        when(videos.save(any())).thenAnswer(inv -> inv.getArgument(0));

        var resp = service.upload("My Video", mp4(new byte[]{1, 2, 3, 4}));

        // id is assigned by JPA @PrePersist (not triggered with a mock repo), so we only
        // assert the status default and that the side effects fired.
        assertEquals("PENDING", resp.status());
        verify(storage).upload(anyString(), any(), anyLong(), anyString());
        verify(rabbit).convertAndSend(anyString(), anyString(), (Object) any());
    }
}

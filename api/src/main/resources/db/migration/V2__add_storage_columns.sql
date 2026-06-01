ALTER TABLE videos
    ADD COLUMN original_path VARCHAR(500),
    ADD COLUMN hls_path      VARCHAR(500);

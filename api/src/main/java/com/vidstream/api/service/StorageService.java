package com.vidstream.api.service;

import io.minio.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.file.Path;

@Slf4j
@Service
public class StorageService {

    private final MinioClient minio;
    private final String bucket;

    public StorageService(MinioClient minio, @Value("${minio.bucket}") String bucket) {
        this.minio  = minio;
        this.bucket = bucket;
        initBucket();
    }

    private void initBucket() {
        try {
            boolean exists = minio.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
            if (!exists) {
                minio.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                log.info("Created MinIO bucket: {}", bucket);
            }
            // Public-read policy: lets HLS.js fetch .m3u8 and .ts files directly from MinIO
            // without auth tokens. Fine for local dev; in prod you'd use a CDN or signed URLs.
            String policy = """
                    {
                      "Version": "2012-10-17",
                      "Statement": [{
                        "Effect": "Allow",
                        "Principal": {"AWS": ["*"]},
                        "Action": ["s3:GetObject"],
                        "Resource": ["arn:aws:s3:::%s/*"]
                      }]
                    }
                    """.formatted(bucket);
            minio.setBucketPolicy(SetBucketPolicyArgs.builder().bucket(bucket).config(policy).build());
        } catch (Exception e) {
            throw new RuntimeException("MinIO initialization failed", e);
        }
    }

    /** Upload a stream (used for raw video file from the multipart upload request). */
    public void upload(String objectPath, InputStream data, long size, String contentType) {
        try {
            minio.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectPath)
                    .stream(data, size, -1)
                    .contentType(contentType)
                    .build());
        } catch (Exception e) {
            throw new RuntimeException("Upload failed: " + objectPath, e);
        }
    }

    /** Upload a local file (used for HLS segments after transcoding). */
    public void uploadFile(String objectPath, Path file, String contentType) {
        try {
            minio.uploadObject(UploadObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectPath)
                    .filename(file.toString())
                    .contentType(contentType)
                    .build());
        } catch (Exception e) {
            throw new RuntimeException("Upload failed: " + objectPath, e);
        }
    }

    /** Download an object to a local file (used to give FFmpeg a local input file). */
    public void downloadToFile(String objectPath, Path destination) {
        try {
            minio.downloadObject(DownloadObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectPath)
                    .filename(destination.toString())
                    .build());
        } catch (Exception e) {
            throw new RuntimeException("Download failed: " + objectPath, e);
        }
    }

    /**
     * URL for an HLS object, routed through Nginx.
     * Nginx caches .ts segments (immutable) and .m3u8 playlists at /var/cache/nginx.
     * objectPath example: "hls/{videoId}/master.m3u8"
     * → browser fetches http://localhost/hls/{videoId}/master.m3u8
     * → Nginx proxies to minio:9000/vidstream/hls/{videoId}/master.m3u8 on MISS
     * → Nginx serves from cache on HIT (X-Cache-Status: HIT in response headers)
     */
    public String publicUrl(String objectPath) {
        return "http://localhost/" + objectPath;
    }
}

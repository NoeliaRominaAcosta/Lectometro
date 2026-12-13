package com.lectometro.readingwrapped.ingestion;

import com.lectometro.readingwrapped.shared.RedisLockSupport;
import com.lectometro.readingwrapped.shared.ResourceNotFoundException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

@Service
public class IngestionService {

    private static final Logger log = LoggerFactory.getLogger(IngestionService.class);
    private static final Duration LOCK_TTL = Duration.ofMinutes(10);

    private final ImportJobRepository importJobRepository;
    private final StringRedisTemplate redisTemplate;
    private final S3Presigner s3Presigner;

    @Value("${app.aws.s3.imports-bucket:reading-wrapped-imports}")
    private String importsBucket;

    public IngestionService(
            ImportJobRepository importJobRepository,
            StringRedisTemplate redisTemplate,
            S3Presigner s3Presigner) {
        this.importJobRepository = importJobRepository;
        this.redisTemplate = redisTemplate;
        this.s3Presigner = s3Presigner;
    }

    public record PresignedUrlResponse(
            UUID jobId,
            String uploadUrl,
            String s3Key,
            int expiresInSeconds,
            String status
    ) {}

    public record PresignedUrlResult(
            boolean conflict,
            PresignedUrlResponse response
    ) {}

    public PresignedUrlResult requestPresignedUrl(
            UUID userId,
            String fileName,
            String fileSha256,
            long fileSizeBytes,
            String sourceFormat) {

        String lockKey = buildUploadLockKey(userId, fileSha256);
        UUID newJobId = UUID.randomUUID();

        Boolean acquired = redisTemplate.opsForValue()
                .setIfAbsent(lockKey, newJobId.toString(), LOCK_TTL);

        if (Boolean.FALSE.equals(acquired)) {
            String existingJobIdStr = redisTemplate.opsForValue().get(lockKey);
            UUID existingJobId = StringUtils.hasText(existingJobIdStr)
                    ? UUID.fromString(existingJobIdStr)
                    : newJobId;
            String existingS3Key = buildS3Key(userId, existingJobId);
            String actualStatus = importJobRepository.findById(existingJobId)
                    .map(job -> job.status().name())
                    .orElse(ImportJobStatus.PENDING.name());
            return new PresignedUrlResult(
                    true,
                    new PresignedUrlResponse(existingJobId, null, existingS3Key, 0, actualStatus)
            );
        }

        String s3Key = buildS3Key(userId, newJobId);
        String normalizedFormat = StringUtils.hasText(sourceFormat) ? sourceFormat.trim().toUpperCase() : "AUTO";
        boolean jobCreated = false;
        try {
            importJobRepository.createJob(newJobId, userId, fileSha256.toLowerCase(), s3Key, normalizedFormat);
            jobCreated = true;
            String uploadUrl = createPresignedPutUrl(s3Key, fileSizeBytes);

            return new PresignedUrlResult(
                    false,
                    new PresignedUrlResponse(newJobId, uploadUrl, s3Key, 300, "PENDING")
            );
        } catch (RuntimeException ex) {
            RedisLockSupport.releaseIfOwner(redisTemplate, lockKey, newJobId.toString());
            if (jobCreated) {
                try {
                    importJobRepository.finalizeJob(
                            newJobId,
                            ImportJobStatus.PENDING,
                            ImportJobStatus.FAILED,
                            0,
                            0,
                            0,
                            List.of(new ImportJobDto.RowErrorDetail(0, s3Key, "Error generando Presigned URL de S3"))
                    );
                } catch (Exception finalizeEx) {
                    log.warn("No se pudo marcar como FAILED el job huérfano {}: {}", newJobId, finalizeEx.getMessage());
                }
            }
            throw ex;
        }
    }

    public ImportJobDto getJobStatus(UUID jobId, UUID requestingUserId) {
        ImportJobDto job = importJobRepository.findById(jobId)
                .orElseThrow(() -> new ResourceNotFoundException("Import job no encontrado: " + jobId));
        if (requestingUserId != null && !requestingUserId.equals(job.userId())) {
            throw new ResourceNotFoundException("Import job no encontrado: " + jobId);
        }
        return job;
    }

    public void releaseUploadLock(UUID userId, String fileSha256) {
        if (userId != null && StringUtils.hasText(fileSha256)) {
            redisTemplate.delete(buildUploadLockKey(userId, fileSha256));
        }
    }

    public void releaseUploadLock(UUID userId, String fileSha256, UUID ownerJobId) {
        if (userId != null && StringUtils.hasText(fileSha256)) {
            if (ownerJobId != null) {
                RedisLockSupport.releaseIfOwner(
                        redisTemplate, buildUploadLockKey(userId, fileSha256), ownerJobId.toString());
            } else {
                releaseUploadLock(userId, fileSha256);
            }
        }
    }

    public static String buildUploadLockKey(UUID userId, String fileSha256) {
        return "import:lock:" + userId + ":" + fileSha256.toLowerCase();
    }

    public static String buildS3Key(UUID userId, UUID jobId) {
        // Convención estricta de BACKEND_SPEC.md: uploads/{userId}/{jobId}.csv
        return "uploads/" + userId + "/" + jobId + ".csv";
    }

    private String createPresignedPutUrl(String s3Key, long fileSizeBytes) {
        PutObjectRequest putObjectRequest = PutObjectRequest.builder()
                .bucket(importsBucket)
                .key(s3Key)
                .contentType("text/csv")
                .contentLength(fileSizeBytes)
                .build();

        PutObjectPresignRequest presignRequest = PutObjectPresignRequest.builder()
                .signatureDuration(Duration.ofSeconds(300))
                .putObjectRequest(putObjectRequest)
                .build();

        PresignedPutObjectRequest presigned = s3Presigner.presignPutObject(presignRequest);
        return presigned.url().toString();
    }
}

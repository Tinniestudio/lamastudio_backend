package com.tinniestudio.worker.processor;

import com.tinniestudio.worker.config.WorkerProperties;
import com.tinniestudio.worker.dto.MediaProcessingJobPayload;
import com.tinniestudio.worker.entity.ProcessingJob;
import com.tinniestudio.worker.entity.VideoAsset;
import com.tinniestudio.worker.entity.VideoVariant;
import com.tinniestudio.worker.ffmpeg.*;
import com.tinniestudio.worker.repository.ProcessingJobRepository;
import com.tinniestudio.worker.repository.VideoAssetRepository;
import com.tinniestudio.worker.repository.VideoVariantRepository;
import com.tinniestudio.worker.storage.WorkerStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class VideoProcessingService {

    private final VideoAssetRepository videoAssetRepo;
    private final VideoVariantRepository videoVariantRepo;
    private final ProcessingJobRepository processingJobRepo;
    private final FFprobeRunner ffprobeRunner;
    private final FFmpegRunner ffmpegRunner;
    private final WorkerStorageService storageService;
    private final WorkerProperties workerProperties;
    private final RabbitTemplate rabbitTemplate;

    // Intentionally NOT @Transactional. The pipeline below (download, transcode
    // multiple resolutions, upload) is I/O-bound and can run for minutes. Spring
    // Data
    // JPA repositories are transactional per call (SimpleJpaRepository wraps each
    // save/find in its own transaction when no transaction is already active), so
    // as
    // long as this method stays free of an enclosing @Transactional, every status
    // write below - marking PROCESSING at the start, each per-stage
    // updateJobStatus,
    // markAssetAndJobFailed()/recordRetryableFailure(), and the final success write
    // -
    // commits independently and immediately. If this method were wrapped in one
    // long
    // transaction, an exception thrown after markAssetAndJobFailed() (e.g. on a
    // non-retryable ValidationException) would roll the whole thing back, erasing
    // the
    // FAILED write and reverting the asset to its pre-processing status - invisible
    // to
    // both retry logic and the stale-job-recovery scan. Do not re-add
    // @Transactional here; if a narrower atomic grouping is ever needed, use a
    // separate
    // collaborator bean with @Transactional(propagation = Propagation.REQUIRES_NEW)
    // on
    // its own methods (self-invocation within this class would not apply the
    // proxy).
    public void process(MediaProcessingJobPayload payload) {
        String jobId = payload.getJobId();
        UUID videoAssetId = payload.getVideoAssetId();

        if (processingJobRepo.existsByJobIdAndStatus(jobId, "DONE")
                || processingJobRepo.existsByJobIdAndStatus(jobId, "FAILED")) {
            // Diagnostic detail (status/attempt/updatedAt) added to pin down the
            // concurrent-delivery
            // race described in
            // docs/superpowers/specs/2026-10-27-media-worker-reliability-design.md
            // §3 the plain "already terminal, skipping" message alone doesn't say which
            // write set
            // it or when, which has made this un-traceable from logs alone so far.
            processingJobRepo.findByJobId(jobId).ifPresentOrElse(
                    j -> log.info("Job {} already terminal (status={}, attempt={}, updatedAt={}), skipping",
                            jobId, j.getStatus(), j.getAttempt(), j.getUpdatedAt()),
                    () -> log.info("Job {} already terminal, skipping", jobId));
            return;
        }

        VideoAsset asset = videoAssetRepo.findById(videoAssetId)
                .orElseThrow(() -> new IllegalStateException("VideoAsset not found: " + videoAssetId));

        ProcessingJob job = getOrCreateJob(jobId, videoAssetId, asset.getProcessingAttempts() + 1);
        asset.setProcessingStatus("PROCESSING");
        asset.setProcessingAttempts(asset.getProcessingAttempts() + 1);
        videoAssetRepo.save(asset);

        Path jobDir = Path.of(workerProperties.getProcessing().getTempDir(), "jobs", jobId);

        try {
            // 2. DOWNLOADING
            updateJobStatus(job, "DOWNLOADING");
            Path inputFile = jobDir.resolve("input.mp4");
            Files.createDirectories(jobDir);
            storageService.download(payload.getStorageKey(), inputFile);
            asset.setFileSizeBytes(Files.size(inputFile));

            // 3. PROBING
            updateJobStatus(job, "PROBING");
            // Trailers may be silent (no audio track) main videos still require one.
            boolean requireAudio = !"TRAILER".equals(asset.getAssetType());
            FFprobeRunner.VideoMetadata meta = ffprobeRunner.probe(inputFile.toString(), requireAudio);
            if (meta.durationSeconds() > workerProperties.getProcessing().getMaxDurationSeconds()) {
                throw new FFprobeRunner.ValidationException(
                        "Video duration " + meta.durationSeconds() + "s exceeds max allowed "
                                + workerProperties.getProcessing().getMaxDurationSeconds() + "s");
            }
            applyMetadataToAsset(asset, meta);

            // Duration-scaled transcode timeout: the flat worker.ffmpeg.timeout-seconds
            // default
            // is enough headroom for a short trailer but can easily be exceeded by just the
            // first resolution tier of a feature-length movie on modest hardware. Scale up
            // to
            // 3x the source's own duration when that's larger than the default, never below
            // it.
            long transcodeTimeoutSeconds = Math.max(
                    workerProperties.getFfmpeg().getTimeoutSeconds(),
                    meta.durationSeconds() * 3L);

            // 4. RESOLUTION LADDER PLANNING
            List<ResolutionLadder.Tier> tiers = ResolutionLadder.forSourceHeight(meta.height());

            // 5. TRANSCODING
            updateJobStatus(job, "TRANSCODING");
            for (ResolutionLadder.Tier tier : tiers) {
                if (isCancelled(videoAssetId)) {
                    log.info("VideoAsset {} was cancelled; stopping before transcoding {}", videoAssetId, tier.label());
                    return;
                }
                Path tierDir = jobDir.resolve(tier.label());
                Files.createDirectories(tierDir);
                ffmpegRunner.transcode(inputFile.toString(), tierDir.toString(),
                        tier.width(), tier.height(), tier.videoBitrate(), tier.audioBitrate(),
                        transcodeTimeoutSeconds);
            }

            // 6. THUMBNAIL GENERATION
            updateJobStatus(job, "THUMBNAIL_GENERATION");
            Path thumbnailPath = jobDir.resolve("thumbnail.jpg");
            ffmpegRunner.generateThumbnail(inputFile.toString(), thumbnailPath.toString(), transcodeTimeoutSeconds);

            // 7. UPLOADING_OUTPUT
            if (isCancelled(videoAssetId)) {
                log.info("VideoAsset {} was cancelled; stopping before uploading output", videoAssetId);
                return;
            }
            updateJobStatus(job, "UPLOADING_OUTPUT");
            // Trailers must stay reachable by anonymous visitors (PlaybackController never
            // issues
            // a signed CloudFront cookie for them), while main-video output is
            // subscription-gated
            // behind one. Segregating the prefix lets CloudFront restrict viewer access to
            // processed/main/* only see CloudFrontSigningService.
            String assetPrefix = "processed/" + ("TRAILER".equals(asset.getAssetType()) ? "trailers/" : "main/")
                    + videoAssetId;
            for (ResolutionLadder.Tier tier : tiers) {
                storageService.uploadDirectory(
                        assetPrefix + "/" + tier.label(),
                        jobDir.resolve(tier.label()));
            }
            String masterKey = assetPrefix + "/master.m3u8";
            String masterContent = MasterPlaylistGenerator.generate(tiers);
            Path masterPath = jobDir.resolve("master.m3u8");
            Files.writeString(masterPath, masterContent);
            storageService.upload(masterKey, masterPath);

            String thumbnailKey = "thumbnails/" + videoAssetId + "/poster.jpg";
            storageService.upload(thumbnailKey, thumbnailPath);

            // 8. FINALIZING
            updateJobStatus(job, "FINALIZING");
            for (ResolutionLadder.Tier tier : tiers) {
                VideoVariant variant = buildVariant(videoAssetId, tier, assetPrefix);
                videoVariantRepo.save(variant);
            }
            asset.setManifestUrl(masterKey);
            asset.setProcessingStatus("READY");
            videoAssetRepo.save(asset);

            job.setStatus("DONE");
            job.setCompletedAt(Instant.now());
            processingJobRepo.save(job);

            // Notify downstream (best-effort; notification service built in Batch 12)
            rabbitTemplate.convertAndSend(
                    com.tinniestudio.worker.config.RabbitConfig.EXCHANGE,
                    "notifications.send",
                    Map.of(
                            "type", "CONTENT_PROCESSED",
                            "videoAssetId", videoAssetId.toString(),
                            "contentId", asset.getContentId() != null ? asset.getContentId().toString() : "",
                            "status", "READY"));

            log.info("VideoAsset {} processed successfully", videoAssetId);

        } catch (FFprobeRunner.ValidationException e) {
            log.error("Non-retryable validation failure for asset {}: {}", videoAssetId, e.getMessage());
            markAssetAndJobFailed(asset, job, e.getMessage());
        } catch (Exception e) {
            log.error("Retryable error processing asset {}: {}", videoAssetId, e.getMessage());
            recordRetryableFailure(job, e.getMessage());
            throw new RetryableProcessingException(e.getMessage(), e);
        } finally {
            cleanup(jobDir);
        }
    }

    private ProcessingJob getOrCreateJob(String jobId, UUID videoAssetId, int attempt) {
        // No optimistic lock on this find-then-write: relies on RetryPublisher only
        // ever
        // scheduling one delayed republish per attempt, so concurrent delivery of the
        // same jobId
        // isn't expected in practice a deliberate tradeoff, not an oversight.
        ProcessingJob job = processingJobRepo.findByJobId(jobId).orElseGet(ProcessingJob::new);
        job.setJobId(jobId);
        job.setVideoAssetId(videoAssetId);
        job.setStatus("VALIDATING");
        job.setAttempt(attempt);
        job.setStageStartedAt(Instant.now());
        job.setErrorMessage(null);
        job.setCompletedAt(null);
        return processingJobRepo.save(job);
    }

    private void updateJobStatus(ProcessingJob job, String status) {
        job.setStatus(status);
        job.setStageStartedAt(Instant.now());
        processingJobRepo.save(job);
    }

    /**
     * Best-effort cancellation check (design spec §3): re-reads the VideoAsset from
     * the DB on
     * every call never trusts the in-memory `asset` held by process(), since
     * PartnerVideoService.cancel() (api-service) sets processingStatus="CANCELLED"
     * directly in
     * the DB from a separate process, independent of and concurrent with this
     * worker's progress.
     * A resolution already mid-transcode when cancellation lands still finishes
     * that one
     * ffmpeg shell-out only the next loop iteration (or the final upload stage) is
     * skipped.
     * Never writes processingStatus itself; that value was already set by the API
     * layer.
     * Returns false if the asset row is gone (defensive nothing left to act on).
     */
    private boolean isCancelled(UUID videoAssetId) {
        return videoAssetRepo.findById(videoAssetId)
                .map(a -> "CANCELLED".equals(a.getProcessingStatus()))
                .orElse(false);
    }

    private void applyMetadataToAsset(VideoAsset asset, FFprobeRunner.VideoMetadata meta) {
        asset.setDurationSeconds(meta.durationSeconds());
        asset.setWidth(meta.width());
        asset.setHeight(meta.height());
        asset.setCodec(meta.codec());
        asset.setBitrate(meta.bitrate());
    }

    private VideoVariant buildVariant(UUID videoAssetId, ResolutionLadder.Tier tier, String assetPrefix) {
        VideoVariant v = new VideoVariant();
        v.setVideoAssetId(videoAssetId);
        v.setResolution(tier.label());
        v.setWidth(tier.width());
        v.setHeight(tier.height());
        v.setBitrate(tier.bitrateValue());
        v.setManifestKey(assetPrefix + "/" + tier.label() + "/playlist.m3u8");
        return v;
    }

    private void markAssetAndJobFailed(VideoAsset asset, ProcessingJob job, String error) {
        asset.setProcessingStatus("FAILED");
        asset.setProcessingError(error);
        videoAssetRepo.save(asset);

        job.setStatus("FAILED");
        job.setErrorMessage(error);
        job.setCompletedAt(Instant.now());
        processingJobRepo.save(job);
    }

    /**
     * A retryable failure records attempt-scoped error info on the ProcessingJob
     * row only
     * the asset stays PROCESSING and the job's status field is left as whatever
     * stage it failed
     * at. getOrCreateJob() clears errorMessage/completedAt on the next attempt. The
     * asset/job
     * are only driven to terminal FAILED by markTerminallyFailed(), called from
     * VideoProcessingConsumer once RetryPublisher reports attempts exhausted.
     */
    private void recordRetryableFailure(ProcessingJob job, String error) {
        job.setErrorMessage(error);
        job.setCompletedAt(Instant.now());
        processingJobRepo.save(job);
    }

    /**
     * Called by VideoProcessingConsumer when RetryPublisher.retryOrFail() throws
     * MaxAttemptsExceededException the terminal FAILED write for a retryable error
     * lives here,
     * not in process() itself, since process() must leave the asset PROCESSING
     * after every
     * individual retryable attempt (see recordRetryableFailure). Loads fresh
     * entities since this
     * runs in a separate method invocation from the process() call that originally
     * failed.
     */
    @Transactional
    public void markTerminallyFailed(UUID videoAssetId, String jobId, String errorMessage) {
        videoAssetRepo.findById(videoAssetId).ifPresent(asset -> {
            asset.setProcessingStatus("FAILED");
            asset.setProcessingError(errorMessage);
            videoAssetRepo.save(asset);
        });
        processingJobRepo.findByJobId(jobId).ifPresent(job -> {
            job.setStatus("FAILED");
            job.setErrorMessage(errorMessage);
            job.setCompletedAt(Instant.now());
            processingJobRepo.save(job);
        });
    }

    private void cleanup(Path jobDir) {
        try {
            if (Files.exists(jobDir)) {
                try (var walk = Files.walk(jobDir)) {
                    walk.sorted(Comparator.reverseOrder())
                            .forEach(p -> {
                                try {
                                    Files.delete(p);
                                } catch (IOException ignored) {
                                }
                            });
                }
            }
        } catch (IOException e) {
            log.warn("Failed to clean up temp dir {}: {}", jobDir, e.getMessage());
        }
    }

    public static class RetryableProcessingException extends RuntimeException {
        public RetryableProcessingException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}

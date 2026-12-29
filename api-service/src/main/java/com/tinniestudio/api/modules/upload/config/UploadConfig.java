package com.tinniestudio.api.modules.upload.config;

import com.tinniestudio.api.shared.entity.DomainEnums.UploadType;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

@Component
public class UploadConfig {

    // Indie/prosumer tier strict MIME check at API layer.
    // RAW_VIDEO covers: MP4, MOV, MKV (universal), MPEG-TS/M2TS (AVCHD cameras),
    // AVI (legacy).
    private static final Map<UploadType, Set<String>> ALLOWED_MIME_TYPES = Map.of(
            UploadType.RAW_VIDEO, Set.of(
                    "video/mp4", // MP4 GoPro, DJI, Sony XAVC-S, Canon, Panasonic, phones
                    "video/quicktime", // MOV Apple, Canon mirrorless, Sony
                    "video/x-matroska", // MKV Android, OBS, Panasonic (RFC-correct MIME type)
                    "video/matroska", // MKV same container, bare (non-"x-") MIME string some browsers/OSes report
                    "video/mp2t", // MPEG-TS (.mts) AVCHD Sony/Panasonic/Canon camcorders
                    "video/x-m2ts", // M2TS (.m2ts) Sony XAVC AVCHD variant
                    "video/x-msvideo", // AVI legacy prosumer DSLR/camcorders
                    "video/avi" // AVI MIME variant
            ),
            UploadType.TRAILER, Set.of("video/mp4", "video/quicktime"),
            UploadType.THUMBNAIL, Set.of("image/jpeg", "image/png", "image/webp"),
            UploadType.SUBTITLE, Set.of("text/vtt", "application/x-subrip"),
            UploadType.PARTNER_LOGO, Set.of("image/jpeg", "image/png", "image/webp"));

    private static final Map<UploadType, Long> MAX_BYTES = Map.of(
            UploadType.RAW_VIDEO, 10L * 1024 * 1024 * 1024, // 10 GB
            UploadType.TRAILER, 2L * 1024 * 1024 * 1024, // 2 GB
            UploadType.THUMBNAIL, 10L * 1024 * 1024, // 10 MB
            UploadType.SUBTITLE, 5L * 1024 * 1024, // 5 MB
            UploadType.PARTNER_LOGO, 5L * 1024 * 1024 // 5 MB
    );

    public static final Duration PRESIGNED_URL_TTL = Duration.ofMinutes(30);
    public static final String VIDEO_PROCESS_QUEUE = "media.video.process";

    // S3 requires every part but the last to be >=5MB. 25MB balances part count for
    // a large
    // file (a 10GB RAW_VIDEO is ~400 parts) against how much a single failed part's
    // retry wastes
    // on a slow connection.
    public static final long MULTIPART_PART_SIZE_BYTES = 25L * 1024 * 1024;

    // A multipart session's window is measured in hours, not the 30-minute
    // single-PUT TTL
    // individual part URLs are separately, freshly presigned per-part (see
    // UploadService.getPartUploadUrl()), so this only bounds how long the *session
    // row itself*
    // (and thus the "resume" lookup) stays valid, not any one signed URL.
    public static final java.time.Duration MULTIPART_SESSION_TTL = java.time.Duration.ofHours(24);

    // Must stay in sync with worker.processing.max-duration-seconds (media-worker's
    // WorkerProperties.Processing.maxDurationSeconds) media-worker is the sole
    // actual
    // enforcer (checked post-upload via ffprobe, during processing). This copy only
    // powers
    // the /uploads/constraints endpoint so partner-web can warn before a multi-GB
    // upload
    // that would otherwise only fail hours later.
    public static final int MAX_DURATION_SECONDS = 14_400; // 4 hours

    public boolean isMimeTypeAllowed(UploadType type, String mimeType) {
        Set<String> allowed = ALLOWED_MIME_TYPES.get(type);
        return allowed != null && allowed.contains(mimeType);
    }

    public long getMaxBytes(UploadType type) {
        return MAX_BYTES.getOrDefault(type, 0L);
    }

    public Set<String> getAllowedMimeTypes(UploadType type) {
        return ALLOWED_MIME_TYPES.getOrDefault(type, Set.of());
    }

    public boolean isAudioRequired(UploadType type) {
        return type == UploadType.RAW_VIDEO;
    }
}

package com.tinniestudio.api.modules.analytics.entity;

import java.io.Serializable;
import java.time.Instant;
import java.util.UUID;
import lombok.*;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class ContentAnalyticsHourlyId implements Serializable {
    private UUID contentId;
    private Instant hourStart;
}

-- V63__add_watch_time_tracking.sql
-- Watch Duration Tracking design (docs/superpowers/specs/2026-11-27-watch-duration-tracking-design.md).

-- Lifetime running total on the content itself, mirroring view_count's existing
-- incremented-on-write pattern.
ALTER TABLE contents ADD COLUMN IF NOT EXISTS watch_time_seconds BIGINT NOT NULL DEFAULT 0;

-- Hourly rollup. Watch-duration only (no views/completions/unique_viewers) — nothing in scope
-- needs hour-level resolution for those, and content_analytics_daily already covers them.
CREATE TABLE IF NOT EXISTS content_analytics_hourly (
    content_id          UUID        NOT NULL REFERENCES contents(id) ON DELETE CASCADE,
    hour_start           TIMESTAMPTZ NOT NULL,
    watch_time_seconds   BIGINT      NOT NULL DEFAULT 0,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (content_id, hour_start)
);

CREATE INDEX IF NOT EXISTS idx_analytics_hourly_content    ON content_analytics_hourly(content_id);
CREATE INDEX IF NOT EXISTS idx_analytics_hourly_hour_start ON content_analytics_hourly(hour_start DESC);

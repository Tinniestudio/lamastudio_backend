package com.tinniestudio.api.shared.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "video_variants")
@Getter
@Setter
@NoArgsConstructor
public class VideoVariant extends BaseEntity {

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "video_asset_id", nullable = false)
  private VideoAsset videoAsset;

  private String resolution;

  private Integer width;

  private Integer height;

  private Long bitrate;

  // video_variants (V27) has manifest_key, not manifest_url, and no storage_key
  // column at all
  // matches media-worker's own VideoVariant entity, which is what actually writes
  // these rows.
  private String manifestKey;

  private Integer segmentCount;
}

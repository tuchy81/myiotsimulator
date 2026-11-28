package com.myiot.contracts.payload;

import com.fasterxml.jackson.annotation.JsonProperty;

/** iiot.std.{site} 레코드 (key = asset_id). */
public record StdRecord(
        @JsonProperty("asset_id") String assetId,
        @JsonProperty("metric_id") String metricId,
        @JsonProperty("ts_ms") long tsMs,
        Object value,
        Quality quality,
        String unit,
        @JsonProperty("is_historical") boolean historical,
        String site,
        @JsonProperty("edge_node_id") String edgeNodeId,
        @JsonProperty("device_id") String deviceId,
        @JsonProperty("source_metric") String sourceMetric,
        @JsonProperty("contract_ver") String contractVer) {}

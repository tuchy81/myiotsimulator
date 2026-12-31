package com.myiot.hub.c09;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** C13 GET /api/bindings/export 한 줄 (C09 가 쓰는 필드만). 유효기간 [validFrom, validTo). */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Binding(long id, String site, String edgeNodeId, String deviceId, String sourceMetric, String assetId, String metricId,
                      String unit, String dataType, long validFrom, Long validTo) {
    public boolean validAt(long ts) {
        return ts >= validFrom && (validTo == null || ts < validTo);
    }

    public String sourceKey() {
        return BindingIndex.key(site, edgeNodeId, deviceId, sourceMetric);
    }
}

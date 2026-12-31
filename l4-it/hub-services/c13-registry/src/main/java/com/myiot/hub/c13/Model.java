package com.myiot.hub.c13;

/** C13 테이블 행 (스키마는 db/migration/V1__registry.sql). */
public final class Model {
    private Model() {}

    public record AssetNode(String id, String parentId, int level, String name, String segment) {}

    public record StdMetric(String metricId, String name, String unit, String dataType, String segment, String description) {}

    /** validFrom 포함, validTo 제외 (null = 열림). */
    public record MetricBinding(Long id, String site, String edgeNodeId, String deviceId, String sourceMetric,
                                String assetId, String metricId, String unit, long validFrom, Long validTo) {
        public boolean validAt(long ts) {
            return ts >= validFrom && (validTo == null || ts < validTo);
        }

        public boolean overlaps(MetricBinding o) {
            long aEnd = validTo == null ? Long.MAX_VALUE : validTo;
            long bEnd = o.validTo == null ? Long.MAX_VALUE : o.validTo;
            return validFrom < bEnd && o.validFrom < aEnd;
        }

        public boolean sameSource(MetricBinding o) {
            return site.equals(o.site) && edgeNodeId.equals(o.edgeNodeId) && deviceId.equals(o.deviceId) && sourceMetric.equals(o.sourceMetric);
        }

        public MetricBinding withId(long newId) {
            return new MetricBinding(newId, site, edgeNodeId, deviceId, sourceMetric, assetId, metricId, unit, validFrom, validTo);
        }
    }

    public record UnsPolicy(String metricId, String kind, boolean retain, Integer republishSec, Integer expireSec) {}

    public record AasBinding(String assetId, String metricId, String shellId, String submodelIdShort, String idShort, String semanticId) {}

    /**
     * C09·C16·C18 가 캐시하는 풀어 쓴 바인딩 (GET /api/bindings/export). unit 은 바인딩 → 표준 메트릭 순으로 정한다.
     */
    public record ExportedBinding(long id, String site, String edgeNodeId, String deviceId, String sourceMetric,
                                  String assetId, String metricId, String unit, String dataType, long validFrom, Long validTo,
                                  String unsPath, String aasShellId, String aasSubmodel, String aasIdShort, String semanticId) {}

    public record Change(long id, long ts, String table, String op, String pk, String actor, String data, Long publishedAt) {}
}

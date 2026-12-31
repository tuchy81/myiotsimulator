package com.myiot.hub.c14;

import com.myiot.contracts.std.StdRecord;

/** 시계열 테이블 한 행. 값은 형식에 따라 네 칸 중 하나만 찬다. */
public record StdRow(String assetId, String metricId, long tsMs, Double valueD, Long valueI, Boolean valueB, String valueS,
                     String quality, String unit, boolean historical, String site, String edgeNodeId, String deviceId,
                     String sourceMetric) {

    public static StdRow of(StdRecord r) {
        Double d = r.getValueCase() == StdRecord.ValueCase.D ? r.getD() : null;
        Long i = r.getValueCase() == StdRecord.ValueCase.I ? r.getI() : null;
        Boolean b = r.getValueCase() == StdRecord.ValueCase.B ? r.getB() : null;
        String s = r.getValueCase() == StdRecord.ValueCase.S ? r.getS() : null;
        return new StdRow(r.getAssetId(), r.getMetricId(), r.getTsMs(), d, i, b, s, r.getQuality().isEmpty() ? "GOOD" : r.getQuality(),
                blank(r.getUnit()), r.getIsHistorical(), blank(r.getSite()), blank(r.getEdgeNodeId()), blank(r.getDeviceId()),
                blank(r.getSourceMetric()));
    }

    public String key() {
        return assetId + "/" + metricId + "/" + tsMs;
    }

    public Object value() {
        return valueD != null ? valueD : valueI != null ? valueI : valueB != null ? valueB : valueS;
    }

    private static String blank(String s) {
        return s == null || s.isEmpty() ? null : s;
    }
}

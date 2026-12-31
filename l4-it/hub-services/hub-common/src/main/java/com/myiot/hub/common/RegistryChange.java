package com.myiot.hub.common;

import java.util.Map;

/**
 * iiot.registry.change 레코드 (C13 → C09·C16·C18, 아키텍처 §8.2: key = 테이블 + PK). 값은 JSON.
 * 계약에 형식이 없어 허브가 정한다 (계약에 올릴 후보).
 *
 * <pre>{ "id": 17, "table": "metric_binding", "op": "UPSERT", "pk": "12", "ts": 1798..., "actor": "operator", "data": {…} }</pre>
 *
 * @param id    C13 변경 기록 번호 (단조 증가)
 * @param table asset_node | std_metric | metric_binding | uns_policy | aas_binding
 * @param op    UPSERT | DELETE
 * @param data  바뀐 뒤의 행 (DELETE 면 지우기 전 행)
 */
public record RegistryChange(long id, String table, String op, String pk, long ts, String actor, Map<String, Object> data) {
    public static final String ASSET_NODE = "asset_node";
    public static final String STD_METRIC = "std_metric";
    public static final String METRIC_BINDING = "metric_binding";
    public static final String UNS_POLICY = "uns_policy";
    public static final String AAS_BINDING = "aas_binding";
    public static final String UPSERT = "UPSERT";
    public static final String DELETE = "DELETE";

    /** Kafka key = "테이블:PK". */
    public String key() {
        return table + ":" + pk;
    }

    public String str(String field) {
        Object v = data == null ? null : data.get(field);
        return v == null ? null : String.valueOf(v);
    }
}

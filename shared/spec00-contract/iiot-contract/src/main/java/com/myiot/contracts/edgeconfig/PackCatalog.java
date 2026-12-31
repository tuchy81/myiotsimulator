package com.myiot.contracts.edgeconfig;

import com.myiot.contracts.connector.ConnectorSchema;
import java.util.Map;

/**
 * 검증에 쓰는 팩 목록 (B16-2). 콘솔은 미러의 카탈로그(D11)에서, C15는 받아서 푼 팩에서 만든다.
 * schema가 null이면 그 팩에 connector.schema.json이 없다는 뜻이고 검증 오류다 (D-4).
 */
public record PackCatalog(Map<String, Pack> drivers, Map<String, Pack> commandLinks) {
    public record Pack(String name, String version, ConnectorSchema schema) {}

    public static PackCatalog empty() { return new PackCatalog(Map.of(), Map.of()); }
}

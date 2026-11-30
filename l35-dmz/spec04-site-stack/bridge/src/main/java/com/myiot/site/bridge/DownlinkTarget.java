package com.myiot.site.bridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.IdRules;
import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaHeaderNames;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;

/**
 * 하향 레코드의 대상(사이트, 엣지)을 찾는다 (스펙 04 §5.2 하향).
 * 순서: Kafka 헤더(site·edgeNodeId) → 명령이면 JWS 페이로드의 target(서명은 검증하지 않고 읽기만) → 레코드 key(edgeNodeId 또는 edgeNodeId/…).
 */
public record DownlinkTarget(String site, String edgeNodeId) {

    public enum Verdict { FORWARD, FOREIGN_SITE, INVALID }

    public static DownlinkTarget resolve(ConsumerRecord<String, byte[]> r, boolean jws) {
        String site = header(r, KafkaHeaderNames.SITE);
        if (site == null) site = header(r, KafkaHeaderNames.GROUP_ID);
        String edge = header(r, KafkaHeaderNames.EDGE_NODE_ID);
        if (jws && (site == null || edge == null) && r.value() != null) {
            try {
                String[] parts = new String(r.value(), StandardCharsets.US_ASCII).trim().split("\\.");
                if (parts.length == 3) {
                    JsonNode target = Json.MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1])).path("target");
                    if (site == null) site = target.path("site").asText(null);
                    if (edge == null) edge = target.path("edgeNodeId").asText(null);
                }
            } catch (Exception ignored) {
                // 형식 오류는 아래에서 INVALID로 처리
            }
        }
        if (edge == null && r.key() != null) {
            String k = r.key();
            int i = k.indexOf('/');
            edge = i < 0 ? k : k.substring(0, i);
        }
        return new DownlinkTarget(site, edge);
    }

    /** 사이트를 알 수 없으면(헤더·페이로드에 없음) 토픽이 사이트별이므로 우리 사이트로 본다. */
    public Verdict verdict(String ownSite) {
        if (!IdRules.isNodeId(edgeNodeId)) return Verdict.INVALID;
        if (site != null && !site.equals(ownSite)) return Verdict.FOREIGN_SITE;
        return Verdict.FORWARD;
    }

    private static String header(ConsumerRecord<?, ?> r, String name) {
        Header h = r.headers().lastHeader(name);
        return h == null || h.value() == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }
}

package com.myiot.site.extadapter;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.payload.TagType;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 소스 1개의 등록 내용 (스펙 04 §7, 콘솔 D9). GET /api/internal/ext-sources 의 원소.
 * username은 ext 리스너 접속 계정이고, 그 계정의 메시지는 ext/v1/{username}/… 로 들어온다.
 */
public record ExtSource(String name, String username, String virtualEdge, String deviceId, Boolean enabled, List<TagMapping> mapping) {

    /** JSON 경로 → 태그, 타입, 단위. */
    public record TagMapping(String path, String tag, TagType type, String engUnit) {}

    public static final String VIRTUAL_EDGE_PREFIX = "EXT-";
    public static final String DEFAULT_DEVICE = "DEV-01";

    public boolean isEnabled() {
        return enabled == null || enabled;
    }

    public String device() {
        return deviceId == null || deviceId.isBlank() ? DEFAULT_DEVICE : deviceId;
    }

    public List<TagMapping> mappings() {
        return mapping == null ? List.of() : mapping;
    }

    /** 문제가 있으면 설명, 없으면 null. 가상 엣지 ID는 EXT-로 시작해야 한다 (스펙 04 §4.2 ACL). */
    public String problem() {
        if (name == null || name.isBlank()) return "name is empty";
        if (username == null || username.isBlank() || username.matches(".*[/+#\\s].*")) return "username is empty or has / + # or blanks";
        if (!IdRules.isNodeId(virtualEdge) || !virtualEdge.startsWith(VIRTUAL_EDGE_PREFIX)) return "virtualEdge must be EXT-{NAME}-{NN} (" + IdRules.NODE_ID.pattern() + "): " + virtualEdge;
        if (!IdRules.isNodeId(device())) return "deviceId violates " + IdRules.NODE_ID.pattern() + ": " + deviceId;
        Set<String> tags = new HashSet<>();
        for (TagMapping m : mappings()) {
            if (m == null) return "mapping entry is null";
            if (!IdRules.isMetricName(m.tag())) return "tag violates local tag rule: " + m.tag();
            if (m.type() == null) return "type is missing for tag " + m.tag();
            if (!tags.add(m.tag())) return "duplicate tag " + m.tag();
            try {
                JsonPath.parse(m.path());
            } catch (IllegalArgumentException e) {
                return e.getMessage();
            }
        }
        return null;
    }
}

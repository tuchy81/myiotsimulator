package com.myiot.contracts.edgeconfig;

import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.IdRules;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.payload.TagType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 엣지 설정 검증 (스펙 00 §8.2, 스펙 04 §8.3): 스키마, ID 형식, 태그 중복, 화이트리스트 범위. */
public final class EdgeConfigValidator {
    private static final Set<String> CONNECTORS = Set.of("opcua", "modbus", "lora", "vendor");

    private EdgeConfigValidator() {}

    public static EdgeConfig parse(String yaml) { return Yaml.read(yaml, EdgeConfig.class); }

    /** 오류 목록. 비어 있으면 통과. expectedEdgeNodeId가 null이 아니면 설정의 edgeNodeId와 같아야 한다. */
    public static List<String> validate(EdgeConfig c, String expectedEdgeNodeId) {
        List<String> e = new ArrayList<>();
        if (c == null) return List.of("empty config");
        if (!EdgeConfig.API_VERSION.equals(c.apiVersion())) e.add("apiVersion must be " + EdgeConfig.API_VERSION);
        if (!EdgeConfig.KIND.equals(c.kind())) e.add("kind must be " + EdgeConfig.KIND);
        if (!IdRules.isNodeId(c.edgeNodeId())) e.add("edgeNodeId invalid: " + c.edgeNodeId());
        else if (expectedEdgeNodeId != null && !expectedEdgeNodeId.equals(c.edgeNodeId()))
            e.add("edgeNodeId " + c.edgeNodeId() + " does not match " + expectedEdgeNodeId);
        if (!IdRules.isNodeId(c.groupId())) e.add("groupId invalid: " + c.groupId());
        if (c.ring() == null || !BundleSpec.RINGS.contains(c.ring())) e.add("ring must be one of " + BundleSpec.RINGS);
        if (c.brokerUrl() == null || !c.brokerUrl().matches("^mqtts://[^:/]+(:\\d+)?$")) e.add("brokerUrl must be mqtts://host[:port]");
        if (c.profiles() == null || !c.profiles().contains("core")) e.add("profiles must include core");
        else for (String p : c.profiles())
            if (!BundleSpec.PROFILES.contains(p) && !p.startsWith("vendor-")) e.add("unknown profile " + p);
        if (c.journal() != null) {
            EdgeConfig.Journal j = c.journal().withDefaults();
            if (j.retainHours() < 1 || j.replayFactor() < 1 || j.rewindSeconds() < 0 || j.commitMs() < 100)
                e.add("journal values out of range");
        }
        Set<String> devices = new HashSet<>();
        if (c.devices() != null) for (EdgeConfig.Device d : c.devices()) {
            String where = "devices[" + d.deviceId() + "]";
            if (!IdRules.isNodeId(d.deviceId())) { e.add(where + ": deviceId invalid"); continue; }
            if (!devices.add(d.deviceId())) e.add(where + ": duplicate deviceId");
            if (d.connector() == null || !CONNECTORS.contains(d.connector())) { e.add(where + ": unknown connector " + d.connector()); continue; }
            if (c.profiles() != null && !d.connector().equals("vendor") && !c.profiles().contains("conn-" + d.connector()))
                e.add(where + ": profile conn-" + d.connector() + " is not enabled");
            if (d.connector().equals("opcua") && (d.endpoint() == null || !d.endpoint().startsWith("opc.tcp://"))) e.add(where + ": endpoint must be opc.tcp://…");
            if (d.connector().equals("modbus") && (d.host() == null && d.endpoint() == null)) e.add(where + ": host required");
            if (d.connector().equals("lora") && (d.brokerUrl() == null || d.topicFilter() == null)) e.add(where + ": brokerUrl and topicFilter required");
            if (d.scanIntervalMs() != null && d.scanIntervalMs() < 100) e.add(where + ": scanIntervalMs must be >= 100");
            Set<String> tags = new HashSet<>();
            if (d.tags() == null || d.tags().isEmpty()) e.add(where + ": tags required");
            else for (EdgeConfig.Tag t : d.tags()) {
                if (!IdRules.isMetricName(t.tag())) { e.add(where + ": tag name invalid: " + t.tag()); continue; }
                if (!tags.add(t.tag())) e.add(where + ": duplicate tag " + t.tag());
                try { TagType.of(t.type()); } catch (RuntimeException x) { e.add(where + "/" + t.tag() + ": unknown type " + t.type()); }
                if (d.connector().equals("opcua") && (t.nodeId() == null || t.nodeId().isBlank())) e.add(where + "/" + t.tag() + ": nodeId required");
                if (d.connector().equals("modbus") && t.address() == null) e.add(where + "/" + t.tag() + ": address required");
            }
            if (d.command() != null) {
                if (c.profiles() != null && !c.profiles().contains("cmd")) e.add(where + ": command requires profile cmd");
                if (d.command().base() == null || d.command().base().isBlank()) e.add(where + ": command.base required");
                if (d.command().whitelist() != null) for (EdgeConfig.Whitelist w : d.command().whitelist()) {
                    if (w.commandCode() == null || w.commandCode() < 1 || w.commandCode() > 65535) e.add(where + ": whitelist commandCode invalid");
                    if (w.tag() == null || !tags.contains(w.tag())) e.add(where + ": whitelist tag not in tags: " + w.tag());
                    if (w.min() == null || w.max() == null || w.min() > w.max()) e.add(where + ": whitelist min/max invalid for " + w.tag());
                }
            }
        }
        return e;
    }
}

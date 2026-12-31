package com.myiot.contracts;

import java.util.List;
import java.util.regex.Pattern;

/** Kafka 토픽 이름 (아키텍처 §9.1, 스펙 00 §6). 토픽 문자열은 이 클래스로만 만든다. */
public final class KafkaTopics {
    public static final String LIFECYCLE = "iiot.device.lifecycle";
    public static final String HEALTH = "iiot.device.health";
    public static final String DEVICE_STATE = "iiot.device.state";
    public static final String SHADOW_REPORTED = "iiot.device.shadow.reported";
    public static final String CMD_RESULT = "iiot.cmd.result";
    public static final String CMD_AUDIT = "iiot.cmd.audit";
    public static final String UNS_STATE = "iiot.uns.state";
    public static final String REGISTRY_CHANGE = "iiot.registry.change";
    public static final Pattern RAW_PATTERN = Pattern.compile("iiot\\.raw\\..*");
    public static final Pattern STD_PATTERN = Pattern.compile("iiot\\.std\\..*");

    /** 사이트별 토픽의 접두어 (끝에 {site}가 붙는다). */
    public static final List<String> PER_SITE_PREFIXES = List.of("iiot.raw.", "iiot.device.birth.", "iiot.std.",
            "iiot.unmapped.", "iiot.dlq.", "iiot.cmd.request.", "iiot.device.shadow.desired.", "iiot.bridge.leader.");

    private KafkaTopics() {}

    public static String raw(String site) { return "iiot.raw." + IdRules.requireNodeId(site, "site"); }
    public static String birth(String site) { return "iiot.device.birth." + IdRules.requireNodeId(site, "site"); }
    public static String std(String site) { return "iiot.std." + IdRules.requireNodeId(site, "site"); }
    public static String unmapped(String site) { return "iiot.unmapped." + IdRules.requireNodeId(site, "site"); }
    public static String dlq(String site) { return "iiot.dlq." + IdRules.requireNodeId(site, "site"); }
    public static String cmdRequest(String site) { return "iiot.cmd.request." + IdRules.requireNodeId(site, "site"); }
    public static String shadowDesired(String site) { return "iiot.device.shadow.desired." + IdRules.requireNodeId(site, "site"); }
    /** B03: Compose 브리지 이중화의 리더 선출용 토픽 (파티션 1). */
    public static String bridgeLeader(String site) { return "iiot.bridge.leader." + IdRules.requireNodeId(site, "site"); }

    /** raw·birth 토픽의 key: {@code edgeNodeId[/deviceId]}. */
    public static String deviceKey(String edgeNodeId, String deviceId) {
        return deviceId == null ? edgeNodeId : edgeNodeId + "/" + deviceId;
    }

    /** "iiot.raw.HHI-D01-P03" → "HHI-D01-P03". 사이트 토픽이 아니면 null. */
    public static String siteOf(String topic) {
        for (String p : PER_SITE_PREFIXES) {
            if (topic.startsWith(p)) return topic.substring(p.length());
        }
        return null;
    }
}

package com.myiot.contracts;

import java.util.regex.Pattern;

/** Kafka 토픽 이름 (01-hub-kafka §1.2). */
public final class KafkaTopics {
    public static final String LIFECYCLE = "iiot.device.lifecycle";
    public static final String HEALTH = "iiot.device.health";
    public static final String CMD_RESULT = "iiot.cmd.result";
    public static final String DEVICE_STATE = "iiot.device.state";
    public static final String CMD_AUDIT = "iiot.cmd.audit";
    public static final Pattern RAW_PATTERN = Pattern.compile("iiot\\.raw\\..*");

    private KafkaTopics() {}

    public static String raw(String site) { return "iiot.raw." + IdRules.requireNodeId(site, "site"); }
    public static String std(String site) { return "iiot.std." + IdRules.requireNodeId(site, "site"); }
    public static String dlq(String site) { return "iiot.dlq." + IdRules.requireNodeId(site, "site"); }
    public static String cmdRequest(String site) { return "iiot.cmd.request." + IdRules.requireNodeId(site, "site"); }
    public static String shadowDesired(String site) { return "iiot.device.shadow.desired." + IdRules.requireNodeId(site, "site"); }

    /** "iiot.raw.HHI-D01-P03" → "HHI-D01-P03". 사이트 토픽이 아니면 null. */
    public static String siteOf(String topic) {
        for (String p : new String[] {"iiot.raw.", "iiot.std.", "iiot.dlq.", "iiot.cmd.request."}) {
            if (topic.startsWith(p)) return topic.substring(p.length());
        }
        return null;
    }
}

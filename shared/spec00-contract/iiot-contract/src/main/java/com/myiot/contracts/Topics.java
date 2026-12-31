package com.myiot.contracts;

import java.util.Optional;

/**
 * MQTT 토픽 조립·파싱 (04-contracts §2). 토픽 문자열은 이 클래스로만 만든다.
 * 조립 메서드는 ID 규칙을 검사하고, 위반 시 IllegalArgumentException을 던진다.
 */
public final class Topics {
    private Topics() {}

    /** 로컬 버스 (C02). */
    public static final class Local {
        public static final String PREFIX = "local/v1/";
        public static final String RAW_ALL = "local/v1/raw/+";
        public static final String BIRTH_ALL = "local/v1/birth/+";
        public static final String CONN_ALL = "local/v1/conn/+";
        public static final String CMD_REQ = "local/v1/cmd/req";
        public static final String CMD_ACK = "local/v1/cmd/ack";
        public static final String CMD_WRITE_ALL = "local/v1/cmd/write/+";
        /** 쓰기 대행 결과 (B05 (6), 드라이버 → C04). */
        public static final String CMD_RESULT_ALL = "local/v1/cmd/result/+";
        /** C04 생존 신호 (B05 (6), 1초 주기, QoS 0). */
        public static final String CMD_ALIVE = "local/v1/cmd/alive";
        public static final String SYS = "local/v1/sys";
        public static final String SHADOW_DESIRED = "local/v1/shadow/desired";
        public static final String SHADOW_REPORTED = "local/v1/shadow/reported";

        private Local() {}

        public static String raw(String deviceId) { return "local/v1/raw/" + IdRules.requireNodeId(deviceId, "deviceId"); }
        public static String birth(String deviceId) { return "local/v1/birth/" + IdRules.requireNodeId(deviceId, "deviceId"); }
        public static String conn(String deviceId) { return "local/v1/conn/" + IdRules.requireNodeId(deviceId, "deviceId"); }
        public static String cmdWrite(String deviceId) { return "local/v1/cmd/write/" + IdRules.requireNodeId(deviceId, "deviceId"); }
        public static String cmdResult(String deviceId) { return "local/v1/cmd/result/" + IdRules.requireNodeId(deviceId, "deviceId"); }

        /** local/v1/{kind}/{deviceId} 형태에서 kind와 deviceId를 꺼낸다. */
        public static Optional<LocalTopic> parse(String topic) {
            if (topic == null || !topic.startsWith(PREFIX)) return Optional.empty();
            String[] p = topic.substring(PREFIX.length()).split("/", -1);
            if (p.length == 2 && (p[0].equals("raw") || p[0].equals("birth") || p[0].equals("conn"))) {
                return IdRules.isNodeId(p[1]) ? Optional.of(new LocalTopic(p[0], p[1])) : Optional.empty();
            }
            if (p.length == 3 && p[0].equals("cmd") && (p[1].equals("write") || p[1].equals("result"))) {
                return IdRules.isNodeId(p[2]) ? Optional.of(new LocalTopic("cmd/" + p[1], p[2])) : Optional.empty();
            }
            return Optional.of(new LocalTopic(String.join("/", p), null));
        }
    }

    public record LocalTopic(String kind, String deviceId) {}

    /** Sparkplug B 네임스페이스 (C06). */
    public static final class Sparkplug {
        public static final String NAMESPACE = "spBv1.0";

        private Sparkplug() {}

        public static String hostId(String group) { return "bridge-" + IdRules.requireNodeId(group, "group"); }
        public static String state(String hostId) { return NAMESPACE + "/STATE/" + hostId; }

        public static String node(String group, MsgType type, String edge) {
            check(type, false);
            return NAMESPACE + "/" + IdRules.requireNodeId(group, "group") + "/" + type.name() + "/" + IdRules.requireNodeId(edge, "edgeNodeId");
        }

        public static String device(String group, MsgType type, String edge, String device) {
            check(type, true);
            return node0(group, type, edge) + "/" + IdRules.requireNodeId(device, "deviceId");
        }

        /** 사이트 내 모든 Sparkplug 메시지 구독 필터. */
        public static String groupFilter(String group) { return NAMESPACE + "/" + IdRules.requireNodeId(group, "group") + "/#"; }

        public static Optional<SparkplugTopic> parse(String topic) {
            if (topic == null) return Optional.empty();
            String[] p = topic.split("/", -1);
            if (p.length < 3 || !p[0].equals(NAMESPACE)) return Optional.empty();
            if (p[1].equals("STATE")) {
                return p.length == 3 ? Optional.of(new SparkplugTopic(null, MsgType.STATE, null, null, p[2])) : Optional.empty();
            }
            MsgType type;
            try {
                type = MsgType.valueOf(p[2]);
            } catch (IllegalArgumentException e) {
                return Optional.empty();
            }
            if (!type.isSparkplug() || type == MsgType.STATE || !IdRules.isNodeId(p[1])) return Optional.empty();
            boolean deviceLevel = type.name().startsWith("D");
            if (deviceLevel && p.length == 5 && IdRules.isNodeId(p[3]) && IdRules.isNodeId(p[4])) {
                return Optional.of(new SparkplugTopic(p[1], type, p[3], p[4], null));
            }
            if (!deviceLevel && p.length == 4 && IdRules.isNodeId(p[3])) {
                return Optional.of(new SparkplugTopic(p[1], type, p[3], null, null));
            }
            return Optional.empty();
        }

        private static String node0(String group, MsgType type, String edge) {
            return NAMESPACE + "/" + IdRules.requireNodeId(group, "group") + "/" + type.name() + "/" + IdRules.requireNodeId(edge, "edgeNodeId");
        }

        private static void check(MsgType type, boolean deviceLevel) {
            if (!type.isSparkplug() || type == MsgType.STATE || type.name().startsWith("D") != deviceLevel) {
                throw new IllegalArgumentException("not a " + (deviceLevel ? "device" : "node") + " message type: " + type);
            }
        }
    }

    /** group은 STATE일 때 null, hostId는 STATE일 때만 채워진다. */
    public record SparkplugTopic(String group, MsgType type, String edgeNodeId, String deviceId, String hostId) {}

    /** iiot/v1 네임스페이스 (명령·섀도, C06). */
    public static final class Iiot {
        public static final String PREFIX = "iiot/v1/";

        private Iiot() {}

        public static String cmdReq(String group, String edge) { return base(group, edge) + "/cmd/req"; }
        public static String cmdAck(String group, String edge) { return base(group, edge) + "/cmd/ack"; }
        public static String shadowDesired(String group, String edge) { return base(group, edge) + "/shadow/desired"; }
        public static String shadowReported(String group, String edge) { return base(group, edge) + "/shadow/reported"; }
        /** 데이터 ack (B02, 브리지 → 엣지, QoS 1, retain 안 함). 계약 1.1. */
        public static String dataAck(String group, String edge) { return base(group, edge) + "/data/ack"; }

        public static String cmdAckFilter(String group) { return PREFIX + IdRules.requireNodeId(group, "group") + "/+/cmd/ack"; }
        public static String shadowReportedFilter(String group) { return PREFIX + IdRules.requireNodeId(group, "group") + "/+/shadow/reported"; }

        public static Optional<IiotTopic> parse(String topic) {
            if (topic == null || !topic.startsWith(PREFIX)) return Optional.empty();
            String[] p = topic.substring(PREFIX.length()).split("/", -1);
            if (p.length != 4 || !IdRules.isNodeId(p[0]) || !IdRules.isNodeId(p[1])) return Optional.empty();
            MsgType t = switch (p[2] + "/" + p[3]) {
                case "cmd/req" -> MsgType.CMD_REQ;
                case "cmd/ack" -> MsgType.CMD_ACK;
                case "shadow/desired" -> MsgType.SHADOW_DESIRED;
                case "shadow/reported" -> MsgType.SHADOW_REPORTED;
                case "data/ack" -> MsgType.DATA_ACK;
                default -> null;
            };
            return t == null ? Optional.empty() : Optional.of(new IiotTopic(p[0], p[1], t));
        }

        private static String base(String group, String edge) {
            return PREFIX + IdRules.requireNodeId(group, "group") + "/" + IdRules.requireNodeId(edge, "edgeNodeId");
        }
    }

    public record IiotTopic(String group, String edgeNodeId, MsgType type) {}
}

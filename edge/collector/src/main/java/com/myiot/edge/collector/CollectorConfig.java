package com.myiot.edge.collector;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.myiot.contracts.IdRules;
import com.myiot.contracts.payload.TagType;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** collector.yml (03-edge §4.3). 로드 시 검증하고, 오류면 기동을 멈춘다. */
public record CollectorConfig(List<DeviceConfig> devices) {
    public static final int MAX_DEVICES = 20;
    public static final int MAX_TAGS = 5000;

    public record DeviceConfig(String deviceId, String protocol, String endpoint, Integer unitId, Integer pollMs,
                               Integer samplingMs, String security, List<TagConfig> tags) {
        /** 폴링 주기: Modbus는 pollMs, OPC UA는 samplingMs (MVP는 둘 다 폴링). */
        public int periodMs() {
            Integer p = pollMs != null ? pollMs : samplingMs;
            return p == null ? 1000 : p;
        }
    }

    /** type: bool | int16 | uint16 | int32 | uint32 | int64 | float32 | float64 | string. */
    public record TagConfig(String name, String address, String nodeId, String type, String byteOrder,
                            Double scale, String unit, Double deadband) {

        public boolean scaled() {
            return scale != null && scale != 1.0;
        }

        /** local/v1/birth 에 알리는 타입. 스케일이 걸린 정수는 실수가 된다. */
        public TagType birthType() {
            if (scaled()) return type.equals("float32") ? TagType.FLOAT : TagType.DOUBLE;
            return switch (type) {
                case "bool" -> TagType.BOOL;
                case "int16", "uint16", "int32" -> TagType.INT32;
                case "uint32", "int64" -> TagType.INT64;
                case "float32" -> TagType.FLOAT;
                case "float64" -> TagType.DOUBLE;
                case "string" -> TagType.STRING;
                default -> throw new IllegalArgumentException("unsupported type " + type);
            };
        }
    }

    public static CollectorConfig load(Path p) throws IOException {
        CollectorConfig c = new ObjectMapper(new YAMLFactory())
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
                .readValue(p.toFile(), CollectorConfig.class);
        c.validate();
        return c;
    }

    void validate() {
        if (devices == null || devices.isEmpty()) throw new IllegalArgumentException("no devices configured");
        if (devices.size() > MAX_DEVICES) throw new IllegalArgumentException("more than " + MAX_DEVICES + " devices");
        Set<String> ids = new HashSet<>();
        int tagCount = 0;
        for (DeviceConfig d : devices) {
            IdRules.requireNodeId(d.deviceId(), "deviceId");
            if (!ids.add(d.deviceId())) throw new IllegalArgumentException("duplicate deviceId " + d.deviceId());
            if (!"modbus-tcp".equals(d.protocol()) && !"opcua".equals(d.protocol())) {
                throw new IllegalArgumentException(d.deviceId() + ": unsupported protocol " + d.protocol());
            }
            if (d.endpoint() == null) throw new IllegalArgumentException(d.deviceId() + ": endpoint missing");
            if (d.periodMs() < 100) throw new IllegalArgumentException(d.deviceId() + ": period < 100ms");
            if (d.tags() == null || d.tags().isEmpty()) throw new IllegalArgumentException(d.deviceId() + ": no tags");
            Set<String> names = new HashSet<>();
            for (TagConfig t : d.tags()) {
                if (!IdRules.isMetricName(t.name())) throw new IllegalArgumentException(d.deviceId() + ": invalid tag name " + t.name());
                if (!names.add(t.name())) throw new IllegalArgumentException(d.deviceId() + ": duplicate tag " + t.name());
                t.birthType(); // 타입 검사
                if (d.protocol().equals("modbus-tcp")) {
                    if (t.address() == null) throw new IllegalArgumentException(d.deviceId() + "/" + t.name() + ": address missing");
                    com.myiot.edge.collector.driver.ModbusAddress.parse(t.address(), t.type());
                } else if (t.nodeId() == null) {
                    throw new IllegalArgumentException(d.deviceId() + "/" + t.name() + ": nodeId missing");
                }
            }
            tagCount += d.tags().size();
        }
        if (tagCount > MAX_TAGS) throw new IllegalArgumentException("more than " + MAX_TAGS + " tags");
    }
}

package com.myiot.edge.collector.driver;

import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.edge.collector.CollectorConfig.DeviceConfig;
import com.myiot.edge.collector.CollectorConfig.TagConfig;
import java.util.List;

/**
 * 설비 프로토콜 드라이버 SPI (03-edge §4.2).
 * read()는 태그 단위 오류를 quality=BAD로 돌려주고, 연결 수준 오류만 예외로 던진다.
 */
public interface ProtocolDriver extends AutoCloseable {
    String protocol();

    void connect(DeviceConfig cfg) throws Exception;

    List<LocalTagValue> read(List<TagConfig> tags) throws Exception;

    boolean isConnected();

    @Override
    void close();

    static ProtocolDriver forProtocol(String protocol) {
        return switch (protocol) {
            case "modbus-tcp" -> new ModbusDriver();
            case "opcua" -> new OpcUaDriver();
            default -> throw new IllegalArgumentException("unsupported protocol " + protocol);
        };
    }

    /** 스케일 적용 후 설정 타입에 맞는 Java 값으로. */
    static Object normalize(TagConfig t, Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n) {
            if (t.scaled()) return n.doubleValue() * t.scale();
            return switch (t.birthType()) {
                case INT32 -> n.intValue();
                case INT64 -> n.longValue();
                case FLOAT -> n.floatValue();
                case DOUBLE -> n.doubleValue();
                case BOOL -> n.doubleValue() != 0;
                case STRING -> String.valueOf(n);
            };
        }
        if (raw instanceof Boolean b) return b;
        return String.valueOf(raw);
    }
}

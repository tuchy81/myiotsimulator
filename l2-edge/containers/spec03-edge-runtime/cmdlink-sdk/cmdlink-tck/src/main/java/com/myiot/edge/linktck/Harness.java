package com.myiot.edge.linktck;

import com.myiot.contracts.edgeconfig.EdgeConfig;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 핸드셰이크 5종 시험의 가짜 PLC 쪽 (B16-4 검수 "시뮬레이터 핸드셰이크 5종"). 시나리오마다 장애를 걸고, 링크가 붙을 엔드포인트와
 * command.params를 돌려준다.
 * <ul>
 *   <li>{@code params}: 링크 스스로 PLC를 흉내 내는 팩(예: demo). 장애는 command.params.fault로 넘긴다</li>
 *   <li>{@code modbus}, {@code opcua}: 시험 도구 안에 {@link FakePlc}를 그 프로토콜 서버로 띄운다</li>
 * </ul>
 */
public interface Harness extends AutoCloseable {
    enum Fault { NONE, REJECT, SILENT, DRIFT }

    /** 시나리오 하나의 접속 설정. */
    record Setup(String endpoint, String base, Map<String, Object> params) {}

    /** 장애 fault로 시나리오를 준비한다. dev: src/tck/command.yaml의 장치. */
    Setup prepare(Fault fault, EdgeConfig.Device dev) throws Exception;

    /** PLC 쪽 거부 사유 (REJECT 장애). */
    default int rejectReason() { return com.myiot.contracts.CommandArea.NAK_STATE; }

    /** 재읽기 불일치 장애의 어긋남. */
    default double driftValue() { return 3.0; }

    @Override
    void close();

    static Harness of(String name) {
        return switch (name) {
            case "params" -> new ParamsHarness();
            case "modbus" -> new ModbusHarness();
            case "opcua" -> new OpcUaHarness();
            default -> throw new IllegalArgumentException("unknown harness " + name + " (none|params|modbus|opcua)");
        };
    }

    /** 링크가 스스로 PLC를 흉내 낸다: command.params에 fault·nakReason·drift를 더한다. */
    final class ParamsHarness implements Harness {
        @Override
        public Setup prepare(Fault fault, EdgeConfig.Device dev) {
            Map<String, Object> p = new LinkedHashMap<>();
            if (dev.command().params() != null) p.putAll(dev.command().params());
            p.put("fault", fault.name().toLowerCase());
            p.put("nakReason", rejectReason());
            p.put("drift", driftValue());
            return new Setup(dev.endpoint(), dev.command().base(), p);
        }

        @Override
        public void close() { }
    }

    /** 프로토콜 서버 + {@link FakePlc}. */
    abstract class FakePlcHarness implements Harness {
        protected final FakePlc plc = new FakePlc();
        private boolean started;

        /** 서버를 띄우고 엔드포인트를 돌려준다. */
        protected abstract String start(EdgeConfig.Device dev) throws Exception;

        private String endpoint;

        @Override
        public Setup prepare(Fault fault, EdgeConfig.Device dev) throws Exception {
            EdgeConfig.Whitelist w = dev.command().whitelist().get(0);
            if (!started) {
                plc.writableTag = w.tag();
                plc.codes = java.util.Set.of(w.commandCode());
                plc.min = w.min();
                plc.max = w.max();
                plc.tags.clear();
                for (EdgeConfig.Tag t : dev.tags()) plc.tags.put(t.tag(), w.min() + (w.max() - w.min()) * 0.25);
                endpoint = start(dev);
                started = true;
            }
            plc.healthy();
            switch (fault) {
                case REJECT -> plc.forceNak = rejectReason();
                case SILENT -> plc.silent = true;
                case DRIFT -> plc.drift = driftValue();
                default -> { }
            }
            return new Setup(endpoint, dev.command().base(), dev.command().params() == null ? Map.of() : dev.command().params());
        }
    }
}

package com.myiot.sim.protocol;

import com.myiot.sim.engine.VirtualPlc;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;

/**
 * 프로토콜 서버 팩토리 목록과 PLC별 서버 배치 (B16-9).
 * 팩토리는 {@link ServiceLoader}로 찾는다 (스레드 컨텍스트 클래스로더 = Spring Boot 실행 jar와 loader.path 플러그인).
 */
public final class ProtocolRegistry {
    /** {@code protocol:}을 적지 않은 PLC의 기본값. 지금까지의 동작과 같다. */
    public static final List<String> DEFAULT_PROTOCOLS = com.myiot.sim.config.SimConfig.DEFAULT_PROTOCOLS;

    /** PLC 1대 × 프로토콜 1개의 배치 결과. */
    public record Binding(VirtualPlc plc, ProtocolServerFactory factory, int port, Map<String, Object> params) {}

    private final Map<String, ProtocolServerFactory> factories;

    public ProtocolRegistry(Iterable<ProtocolServerFactory> found) {
        Map<String, ProtocolServerFactory> m = new LinkedHashMap<>();
        for (ProtocolServerFactory f : found) {
            String n = f.name();
            if (n == null || !n.matches("[a-z0-9][a-z0-9-]*"))
                throw new IllegalStateException("프로토콜 이름이 규칙에 맞지 않는다: " + n + " (" + f.getClass().getName() + ")");
            ProtocolServerFactory old = m.putIfAbsent(n, f);
            if (old != null && old.getClass() != f.getClass())
                throw new IllegalStateException("프로토콜 이름 중복: " + n + " (" + old.getClass().getName() + ", " + f.getClass().getName() + ")");
        }
        this.factories = m;
    }

    /** 클래스패스의 {@code META-INF/services/com.myiot.sim.protocol.ProtocolServerFactory}를 모두 읽는다. */
    public static ProtocolRegistry discover() {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        if (cl == null) cl = ProtocolRegistry.class.getClassLoader();
        return new ProtocolRegistry(ServiceLoader.load(ProtocolServerFactory.class, cl));
    }

    public List<String> names() { return new ArrayList<>(factories.keySet()); }

    public ProtocolServerFactory factory(String name) {
        ProtocolServerFactory f = factories.get(name);
        if (f == null) throw new IllegalArgumentException("프로토콜 서버가 없다: " + name + " (있는 것: " + names() + ")");
        return f;
    }

    /**
     * 설정의 {@code protocol:}대로 PLC별 서버를 배치하고 포트를 정한다.
     * opcua·modbus는 기존 {@code opcua.port}·{@code modbus.port} 결과를 쓴다. 그 밖은 {@code params.<이름>.port},
     * 없으면 팩토리 {@code defaultPort()}부터 다른 서버와 겹치지 않는 빈 번호.
     */
    public List<Binding> plan(List<VirtualPlc> plcs) {
        Set<Integer> used = new HashSet<>();
        for (VirtualPlc p : plcs) {
            if (p.protocols().contains("opcua")) used.add(p.opcuaPort);
            if (p.protocols().contains("modbus")) used.add(p.modbusPort);
            for (String n : p.protocols()) {
                if (port(p.protocolParams(n)) instanceof Integer x && x > 0 && !isBuiltin(n) && !used.add(x))
                    throw new IllegalArgumentException(p.deviceId + ": " + n + " 포트 중복 " + x);
            }
        }
        Map<String, Integer> next = new LinkedHashMap<>();
        List<Binding> out = new ArrayList<>();
        for (VirtualPlc p : plcs) {
            if (new HashSet<>(p.protocols()).size() != p.protocols().size())
                throw new IllegalArgumentException(p.deviceId + ": protocol 중복 " + p.protocols());
            for (String n : p.protocols()) {
                ProtocolServerFactory f = factory(n);
                Map<String, Object> params = p.protocolParams(n);
                int port;
                if ("opcua".equals(n)) port = p.opcuaPort;
                else if ("modbus".equals(n)) port = p.modbusPort;
                else if (port(params) instanceof Integer x) port = x;
                else if (f.defaultPort() <= 0) port = 0;
                else {
                    int c = next.getOrDefault(n, f.defaultPort());
                    while (used.contains(c)) c++;
                    used.add(c);
                    next.put(n, c + 1);
                    port = c;
                }
                out.add(new Binding(p, f, port, params));
            }
        }
        return out;
    }

    private static boolean isBuiltin(String n) { return "opcua".equals(n) || "modbus".equals(n); }

    private static Integer port(Map<String, Object> params) {
        Object v = params.get("port");
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(v.toString().trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("params.port 가 숫자가 아니다: " + v);
        }
    }
}

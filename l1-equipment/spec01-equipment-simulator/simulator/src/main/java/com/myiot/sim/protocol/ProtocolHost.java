package com.myiot.sim.protocol;

import com.myiot.sim.engine.VirtualPlc;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 가상 PLC 1대의 프로토콜 서버 묶음 (B16-9). 서버를 열고 닫고, disconnect 장애에 맞춰 다시 만든다.
 * 프로토콜 종류를 모른다 (팩토리와 {@link ProtocolServer}만 쓴다).
 */
public final class ProtocolHost implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(ProtocolHost.class);

    private static final class Slot {
        final ProtocolServerFactory factory;
        final ProtocolContext ctx;
        volatile ProtocolServer server;
        volatile String lastEndpoint;

        Slot(ProtocolServerFactory factory, ProtocolContext ctx) {
            this.factory = factory;
            this.ctx = ctx;
        }
    }

    private final VirtualPlc plc;
    private final Map<String, Slot> slots = new LinkedHashMap<>();

    public ProtocolHost(VirtualPlc plc, List<ProtocolRegistry.Binding> bindings, List<VirtualPlc> all, List<String> hosts) {
        this.plc = plc;
        CommandAreaAccess cmd = new CommandAreaAccess(plc);
        ProtocolFaults faults = ProtocolFaults.of(plc);
        for (ProtocolRegistry.Binding b : bindings) {
            if (b.plc() != plc) continue;
            String name = b.factory().name();
            ProtocolContext ctx = new Ctx(name, plc, all, b.port(), hosts, b.params(), cmd, faults);
            slots.put(name, new Slot(b.factory(), ctx));
        }
    }

    public VirtualPlc plc() { return plc; }

    public List<String> protocols() { return new ArrayList<>(slots.keySet()); }

    /** 모든 서버를 만들어 연다. 하나라도 실패하면 연 것을 닫고 예외를 던진다. */
    public synchronized void start() throws Exception {
        try {
            for (Slot s : slots.values()) open(s);
        } catch (Exception e) {
            closeAll();
            throw e;
        }
    }

    private void open(Slot s) throws Exception {
        if (s.server != null) return;
        ProtocolServer srv = s.factory.create(s.ctx);
        try {
            srv.start();
        } catch (Exception e) {
            srv.close();
            throw e;
        }
        s.server = srv;
        if (srv.endpoint() != null) s.lastEndpoint = srv.endpoint();
    }

    private void closeAll() {
        List<Slot> rev = new ArrayList<>(slots.values());
        Collections.reverse(rev);
        for (Slot s : rev) {
            ProtocolServer srv = s.server;
            s.server = null;
            if (srv == null) continue;
            try {
                srv.close();
            } catch (RuntimeException e) {
                log.warn("{} {} 닫기 오류: {}", plc.deviceId, s.factory.name(), e.toString());
            }
        }
    }

    /** disconnect 장애 상태에 맞춘다: 걸렸으면 모두 닫고, 풀렸으면 없는 서버를 새로 만들어 연다 (스펙 01 §5). */
    public synchronized void reconcile() throws Exception {
        boolean anyOpen = slots.values().stream().anyMatch(s -> s.server != null);
        if (plc.isDisconnected()) {
            if (anyOpen) {
                closeAll();
                log.warn("{}: 접속 끊기 장애 시작 ({} 닫음)", plc.deviceId, protocols());
            }
        } else if (!listening()) {
            start();
            log.info("{}: 접속 복귀 ({} 다시 엶)", plc.deviceId, protocols());
        }
    }

    /** 모든 서버가 접속을 받는 중인가. 서버가 하나도 없으면 거짓. */
    public boolean listening() {
        if (slots.isEmpty()) return false;
        for (Slot s : slots.values()) {
            ProtocolServer srv = s.server;
            if (srv == null || !srv.isRunning()) return false;
        }
        return true;
    }

    public int clients() {
        int n = 0;
        for (String p : slots.keySet()) n += clients(p);
        return n;
    }

    public int clients(String protocol) {
        Slot s = slots.get(protocol);
        ProtocolServer srv = s == null ? null : s.server;
        return srv == null ? 0 : srv.clients();
    }

    /** 지금 열려 있는 서버. 닫혀 있거나 설정에 없으면 null. */
    public ProtocolServer server(String protocol) {
        Slot s = slots.get(protocol);
        return s == null ? null : s.server;
    }

    public ProtocolContext context(String protocol) {
        Slot s = slots.get(protocol);
        return s == null ? null : s.ctx;
    }

    /** 화면용 엔드포인트. 서버가 닫혀 있어도 설정 기준 값을 낸다. */
    public String endpoint(String protocol) {
        Slot s = slots.get(protocol);
        if (s == null) return null;
        ProtocolServer srv = s.server;
        String e = srv == null ? s.lastEndpoint : srv.endpoint();
        return e != null ? e : s.ctx.protocol() + "://" + s.ctx.advertisedHosts().stream().findFirst().orElse("") + ":" + s.ctx.port();
    }

    @Override
    public synchronized void close() { closeAll(); }

    private record Ctx(String protocol, VirtualPlc plc, List<VirtualPlc> plcs, int port, List<String> advertisedHosts,
                       Map<String, Object> params, CommandAreaAccess commandArea, ProtocolFaults faults)
            implements ProtocolContext {}
}

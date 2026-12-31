package com.myiot.edge.driver.modbus;

import com.ghgande.j2mod.modbus.ModbusSlaveException;
import com.ghgande.j2mod.modbus.facade.ModbusTCPMaster;
import com.ghgande.j2mod.modbus.procimg.Register;
import com.myiot.edge.spi.CollectorDriver;
import com.myiot.edge.spi.DriverContext;
import com.myiot.edge.spi.DriverException;
import com.myiot.edge.spi.DriverHealth;
import com.myiot.edge.spi.Params;
import com.myiot.edge.spi.TagDescriptor;
import com.myiot.edge.spi.TagSample;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Modbus TCP 드라이버 (스펙 03 §5.2, B05로 팩 분리). 폴링형이고 연속 주소는 한 요청으로 묶어 읽는다 (최대 120워드).
 * 예외 응답은 그 묶음의 태그를 BAD로 내고, 통신 오류는 DriverException으로 올려 호스트가 다시 연결하게 한다 (스펙 00 §3.2).
 * 2.0.0 (B16-5·6): 수집 SPI 2, 읽기 전용. 태그 addr = holding register 주소(10진 문자열), 태그 params.words,
 * 장치 endpoint(tcp://host:port) 또는 params.host·port, params.unitId. 명령 영역 쓰기는 C04 명령 링크 modbus가 한다.
 */
final class ModbusDriver implements CollectorDriver {
    static final int MAX_WORDS = 120;
    private static final int TIMEOUT_MS = 3000;

    record Item(String tag, String type, int address, int words) {
        int end() {
            return address + words;
        }
    }

    private final DriverContext ctx;
    private final List<List<Item>> groups;
    private final AtomicLong errors = new AtomicLong();
    private ModbusTCPMaster master;
    private String host;
    private int port;
    private int unitId;
    private volatile String reason = "not connected";

    ModbusDriver(DriverContext ctx) {
        this.ctx = ctx;
        this.groups = group(items(ctx));
    }

    static List<Item> items(DriverContext ctx) {
        List<Item> items = new ArrayList<>();
        for (DriverContext.TagConfig t : ctx.tags()) {
            if (t.addr() == null || !t.addr().trim().matches("[0-9]+"))
                throw new IllegalArgumentException(ctx.deviceId() + "/" + t.tag() + ": addr must be a register number: " + t.addr());
            Object w = t.params() == null ? null : t.params().get("words");
            int words = w == null ? WordCodec.defaultWords(t.type()) : Integer.parseInt(String.valueOf(w).trim());
            items.add(new Item(t.tag(), t.type(), Integer.parseInt(t.addr().trim()), words));
        }
        return items;
    }

    /** 주소순으로 정렬해 빈틈 없이 이어지는 태그를 한 묶음으로 만든다. */
    static List<List<Item>> group(List<Item> items) {
        List<Item> sorted = new ArrayList<>(items);
        sorted.sort(Comparator.comparingInt(Item::address));
        List<List<Item>> out = new ArrayList<>();
        List<Item> cur = null;
        int curEnd = -1;
        for (Item it : sorted) {
            if (cur != null && it.address() <= curEnd && Math.max(curEnd, it.end()) - cur.get(0).address() <= MAX_WORDS) {
                cur.add(it);
                curEnd = Math.max(curEnd, it.end());
            } else {
                cur = new ArrayList<>(List.of(it));
                out.add(cur);
                curEnd = it.end();
            }
        }
        return out;
    }

    /** 접속 대상: endpoint(tcp://host:port)가 있으면 그것, 없으면 params.host·port. unitId는 params (기본 1). */
    void resolve() throws DriverException {
        Map<String, Object> p = ctx.params();
        host = Params.string(p, "host", null);
        port = Params.integer(p, "port", 502);
        if (ctx.endpoint() != null && !ctx.endpoint().isBlank()) {
            URI u;
            try {
                u = URI.create(ctx.endpoint());
            } catch (IllegalArgumentException e) {
                throw new DriverException("config", "endpoint invalid: " + ctx.endpoint());
            }
            if (!"tcp".equals(u.getScheme()) || u.getHost() == null) throw new DriverException("config", "endpoint must be tcp://host[:port]: " + ctx.endpoint());
            host = u.getHost();
            if (u.getPort() > 0) port = u.getPort();
        }
        if (host == null || host.isBlank()) throw new DriverException("config", ctx.deviceId() + ": endpoint or params.host required");
        unitId = Params.integer(p, "unitId", 1);
    }

    String host() { return host; }

    int port() { return port; }

    int unitId() { return unitId; }

    @Override
    public void connect() throws DriverException {
        resolve();
        try {
            master = new ModbusTCPMaster(host, port, TIMEOUT_MS, false);
            master.connect();
            reason = null;
        } catch (Exception e) {
            errors.incrementAndGet();
            close();
            reason = "connect " + host + ":" + port + ": " + e.getMessage();
            throw new DriverException("connect", reason, e);
        }
    }

    @Override
    public List<TagDescriptor> describe() {
        return ctx.tags().stream().map(t -> new TagDescriptor(t.tag(), t.type(), t.engUnit())).toList();
    }

    @Override
    public Mode mode() {
        return Mode.POLL;
    }

    @Override
    public List<TagSample> poll() throws DriverException {
        if (master == null) throw new DriverException("state", "not connected");
        long ts = System.currentTimeMillis();
        Map<String, TagSample> out = new LinkedHashMap<>();
        try {
            for (List<Item> g : groups) read(g, ts, out);
        } catch (Exception e) {
            errors.incrementAndGet();
            reason = String.valueOf(e.getMessage());
            throw new DriverException("io", reason, e);
        }
        List<TagSample> ordered = new ArrayList<>();
        for (DriverContext.TagConfig t : ctx.tags()) if (out.containsKey(t.tag())) ordered.add(out.get(t.tag()));
        return ordered;
    }

    private void read(List<Item> g, long ts, Map<String, TagSample> out) throws Exception {
        int from = g.get(0).address();
        int count = g.stream().mapToInt(Item::end).max().orElse(from) - from;
        try {
            Register[] regs = master.readMultipleRegisters(unitId, from, count);
            for (Item it : g) {
                int[] words = new int[it.words()];
                for (int i = 0; i < words.length; i++) words[i] = regs[it.address() - from + i].getValue();
                Object raw;
                try {
                    raw = WordCodec.decode(it.type(), words);
                } catch (RuntimeException e) {
                    raw = null;
                }
                out.put(it.tag(), raw == null ? new TagSample(it.tag(), null, "BAD", ts) : new TagSample(it.tag(), raw, "GOOD", ts));
            }
        } catch (ModbusSlaveException e) {
            // 예외 응답: 묶음을 풀어 문제 주소만 BAD로 낸다
            if (g.size() > 1) {
                for (Item it : g) read(List.of(it), ts, out);
            } else {
                errors.incrementAndGet();
                out.put(g.get(0).tag(), new TagSample(g.get(0).tag(), null, "BAD", ts));
            }
        }
    }

    @Override
    public DriverHealth health() {
        return new DriverHealth(master != null && reason == null, reason, errors.get(), ModbusDriverFactory.VERSION);
    }

    @Override
    public void close() {
        if (master != null) {
            try {
                master.disconnect();
            } catch (Exception ignored) {
                // 이미 끊김
            }
            master = null;
        }
    }
}

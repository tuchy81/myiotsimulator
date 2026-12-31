package com.myiot.edge.driver.modbus;

import com.ghgande.j2mod.modbus.ModbusSlaveException;
import com.ghgande.j2mod.modbus.facade.ModbusTCPMaster;
import com.ghgande.j2mod.modbus.procimg.Register;
import com.myiot.edge.driver.cmdarea.CommandAreaDriver;
import com.myiot.edge.spi.CollectorDriver;
import com.myiot.edge.spi.CommandWrite;
import com.myiot.edge.spi.DriverContext;
import com.myiot.edge.spi.DriverException;
import com.myiot.edge.spi.DriverHealth;
import com.myiot.edge.spi.TagDescriptor;
import com.myiot.edge.spi.TagSample;
import com.myiot.edge.spi.WriteOutcome;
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
    private final CommandAreaDriver cmd;
    private ModbusTCPMaster master;
    private String host;
    private int port;
    private int unitId;
    private volatile String reason = "not connected";

    ModbusDriver(DriverContext ctx) {
        this.ctx = ctx;
        this.groups = group(items(ctx));
        this.cmd = new CommandAreaDriver(() -> {
            try {
                resolve();
                return new ModbusCmdLink(host, port, unitId, commandBase());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    static List<Item> items(DriverContext ctx) {
        List<Item> items = new ArrayList<>();
        for (DriverContext.TagConfig t : ctx.tags()) {
            if (t.address() == null) throw new IllegalArgumentException(ctx.deviceId() + "/" + t.tag() + ": address required");
            items.add(new Item(t.tag(), t.type(), t.address(), t.words() == null ? WordCodec.defaultWords(t.type()) : t.words()));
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

    /** 명령 영역 베이스: command.options.modbusBase → command.base (숫자 문자열). */
    @SuppressWarnings("unchecked")
    int commandBase() {
        Object opts = ctx.params().get("commandOptions");
        Object mb = opts instanceof Map<?, ?> m ? ((Map<String, Object>) m).get("modbusBase") : null;
        Object v = mb != null ? mb : ctx.commandBase();
        if (v == null) throw new IllegalArgumentException("command.base missing");
        return Integer.parseInt(String.valueOf(v).trim());
    }

    private void resolve() throws DriverException {
        host = ctx.host();
        port = ctx.port() == null ? 502 : ctx.port();
        if (host == null && ctx.endpoint() != null) { // tcp://host:port 표기도 받는다
            URI u = URI.create(ctx.endpoint());
            host = u.getHost();
            if (u.getPort() > 0) port = u.getPort();
        }
        if (host == null) throw new DriverException("config", ctx.deviceId() + ": host required");
        unitId = ctx.unitId() == null ? 1 : ctx.unitId();
    }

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
    public WriteOutcome write(CommandWrite c) throws DriverException {
        return cmd.write(c);
    }

    @Override
    public void heartbeat(long counter) throws DriverException {
        cmd.heartbeat(counter);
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
        cmd.close();
    }
}

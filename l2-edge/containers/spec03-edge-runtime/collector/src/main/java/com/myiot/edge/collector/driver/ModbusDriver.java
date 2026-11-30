package com.myiot.edge.collector.driver;

import com.ghgande.j2mod.modbus.ModbusSlaveException;
import com.ghgande.j2mod.modbus.facade.ModbusTCPMaster;
import com.ghgande.j2mod.modbus.procimg.Register;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.TagType;
import com.myiot.edge.collector.Values;
import com.myiot.edge.common.ModbusCodec;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Modbus TCP 드라이버 (j2mod). 주기 폴링이고 연속 주소는 한 요청으로 묶어 읽는다 (최대 120워드).
 * 예외 응답은 그 묶음의 태그를 BAD로 내고, 통신 오류는 예외로 올려 다시 연결하게 한다 (스펙 00 §3.2).
 */
public final class ModbusDriver implements Driver {
    static final int MAX_WORDS = 120;
    private static final int TIMEOUT_MS = 3000;

    public record Item(String tag, TagType type, int address, int words) {
        int end() {
            return address + words;
        }
    }

    private final EdgeConfig.Device cfg;
    private final List<List<Item>> groups;
    private ModbusTCPMaster master;
    private int unitId;

    public ModbusDriver(EdgeConfig.Device cfg) {
        this.cfg = cfg;
        this.groups = group(items(cfg));
    }

    static List<Item> items(EdgeConfig.Device cfg) {
        List<Item> items = new ArrayList<>();
        for (EdgeConfig.Tag t : cfg.tags()) {
            if (t.address() == null) throw new IllegalArgumentException(cfg.deviceId() + "/" + t.tag() + ": address required");
            TagType type = TagType.of(t.type());
            items.add(new Item(t.tag(), type, t.address(), t.words() == null ? ModbusCodec.defaultWords(type) : t.words()));
        }
        return items;
    }

    /** 주소순으로 정렬해 빈틈 없이 이어지는 태그를 한 묶음으로 만든다. */
    public static List<List<Item>> group(List<Item> items) {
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

    @Override
    public void connect() throws Exception {
        String host = cfg.host();
        int port = cfg.port() == null ? 502 : cfg.port();
        if (host == null && cfg.endpoint() != null) { // tcp://host:port 표기도 받는다
            URI u = URI.create(cfg.endpoint());
            host = u.getHost();
            if (u.getPort() > 0) port = u.getPort();
        }
        if (host == null) throw new IllegalArgumentException(cfg.deviceId() + ": host required");
        unitId = cfg.unitId() == null ? 1 : cfg.unitId();
        master = new ModbusTCPMaster(host, port, TIMEOUT_MS, false);
        master.connect();
    }

    @Override
    public List<LocalTagValue> collect() throws Exception {
        long ts = System.currentTimeMillis();
        Map<String, LocalTagValue> out = new LinkedHashMap<>();
        for (List<Item> g : groups) read(g, ts, out);
        List<LocalTagValue> ordered = new ArrayList<>();
        for (EdgeConfig.Tag t : cfg.tags()) if (out.containsKey(t.tag())) ordered.add(out.get(t.tag()));
        return ordered;
    }

    private void read(List<Item> g, long ts, Map<String, LocalTagValue> out) throws Exception {
        int from = g.get(0).address();
        int count = g.stream().mapToInt(Item::end).max().orElse(from) - from;
        try {
            Register[] regs = master.readMultipleRegisters(unitId, from, count);
            for (Item it : g) {
                int[] words = new int[it.words()];
                for (int i = 0; i < words.length; i++) words[i] = regs[it.address() - from + i].getValue();
                Object raw;
                try {
                    raw = ModbusCodec.decode(it.type(), words);
                } catch (RuntimeException e) {
                    raw = null;
                }
                out.put(it.tag(), Values.of(it.tag(), it.type(), ts, raw, Quality.GOOD));
            }
        } catch (ModbusSlaveException e) {
            // 예외 응답: 묶음을 풀어 문제 주소만 BAD로 낸다
            if (g.size() > 1) {
                for (Item it : g) read(List.of(it), ts, out);
            } else {
                out.put(g.get(0).tag(), new LocalTagValue(g.get(0).tag(), ts, null, Quality.BAD));
            }
        }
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

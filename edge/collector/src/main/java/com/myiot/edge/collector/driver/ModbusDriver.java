package com.myiot.edge.collector.driver;

import com.ghgande.j2mod.modbus.ModbusSlaveException;
import com.ghgande.j2mod.modbus.facade.ModbusTCPMaster;
import com.ghgande.j2mod.modbus.procimg.InputRegister;
import com.ghgande.j2mod.modbus.util.BitVector;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.edge.collector.CollectorConfig.DeviceConfig;
import com.myiot.edge.collector.CollectorConfig.TagConfig;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Modbus TCP 드라이버 (j2mod). 같은 테이블의 인접 태그는 한 번의 요청으로 묶어 읽는다(최대 120 워드 / 1000 비트).
 * 예외 응답(ILLEGAL ADDRESS 등)은 해당 묶음의 태그만 BAD로 표시하고, 통신 오류는 예외로 올려 재연결하게 한다.
 */
public class ModbusDriver implements ProtocolDriver {
    private static final int MAX_WORDS = 120;
    private static final int MAX_BITS = 1000;
    private static final int TIMEOUT_MS = 3000;

    private ModbusTCPMaster master;
    private int unitId;

    @Override
    public String protocol() {
        return "modbus-tcp";
    }

    @Override
    public void connect(DeviceConfig cfg) throws Exception {
        URI uri = URI.create(cfg.endpoint());
        unitId = cfg.unitId() == null ? 1 : cfg.unitId();
        master = new ModbusTCPMaster(uri.getHost(), uri.getPort() < 0 ? 502 : uri.getPort(), TIMEOUT_MS, false);
        master.connect();
    }

    @Override
    public List<LocalTagValue> read(List<TagConfig> tags) throws Exception {
        long ts = System.currentTimeMillis();
        Map<String, LocalTagValue> out = new LinkedHashMap<>();
        for (List<Item> chunk : chunks(tags)) {
            readChunk(chunk, ts, out);
        }
        // 설정 순서대로 돌려준다
        List<LocalTagValue> ordered = new ArrayList<>();
        for (TagConfig t : tags) if (out.containsKey(t.name())) ordered.add(out.get(t.name()));
        return ordered;
    }

    /** 묶음 읽기. 예외 응답이면 태그별로 다시 읽어 문제 주소만 BAD로 표시한다. */
    private void readChunk(List<Item> chunk, long ts, Map<String, LocalTagValue> out) throws Exception {
        {
            String table = chunk.get(0).addr.table();
            int from = chunk.get(0).addr.offset();
            Item last = chunk.get(chunk.size() - 1);
            int count = last.addr.offset() + last.addr.words() - from;
            try {
                switch (table) {
                    case "HR", "IR" -> {
                        InputRegister[] regs = table.equals("HR")
                                ? master.readMultipleRegisters(unitId, from, count)
                                : master.readInputRegisters(unitId, from, count);
                        for (Item it : chunk) {
                            int[] words = new int[it.addr.words()];
                            for (int i = 0; i < words.length; i++) words[i] = regs[it.addr.offset() - from + i].getValue();
                            Number n = RegisterCodec.decode(it.tag.type(), words, it.tag.byteOrder());
                            Object v = it.tag.type().equals("bool") ? n.intValue() != 0 : n;
                            out.put(it.tag.name(), new LocalTagValue(it.tag.name(), ts, ProtocolDriver.normalize(it.tag, v), Quality.GOOD));
                        }
                    }
                    default -> {
                        BitVector bits = table.equals("CO")
                                ? master.readCoils(unitId, from, count)
                                : master.readInputDiscretes(unitId, from, count);
                        for (Item it : chunk) {
                            out.put(it.tag.name(), new LocalTagValue(it.tag.name(), ts, bits.getBit(it.addr.offset() - from), Quality.GOOD));
                        }
                    }
                }
            } catch (ModbusSlaveException e) {
                if (chunk.size() > 1) {
                    for (Item it : chunk) readChunk(List.of(it), ts, out);
                } else {
                    out.put(chunk.get(0).tag.name(), new LocalTagValue(chunk.get(0).tag.name(), ts, null, Quality.BAD));
                }
            }
        }
    }

    private record Item(TagConfig tag, ModbusAddress addr) {}

    static List<List<Item>> chunks(List<TagConfig> tags) {
        List<Item> items = new ArrayList<>();
        for (TagConfig t : tags) items.add(new Item(t, ModbusAddress.parse(t.address(), t.type())));
        items.sort(Comparator.comparing((Item i) -> i.addr.table()).thenComparingInt(i -> i.addr.offset()));
        List<List<Item>> chunks = new ArrayList<>();
        List<Item> cur = null;
        for (Item it : items) {
            boolean bits = it.addr.table().equals("CO") || it.addr.table().equals("DI");
            int limit = bits ? MAX_BITS : MAX_WORDS;
            if (cur != null && cur.get(0).addr.table().equals(it.addr.table())
                    && it.addr.offset() + it.addr.words() - cur.get(0).addr.offset() <= limit) {
                cur.add(it);
            } else {
                cur = new ArrayList<>();
                cur.add(it);
                chunks.add(cur);
            }
        }
        return chunks;
    }

    @Override
    public boolean isConnected() {
        return master != null && master.isConnected();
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

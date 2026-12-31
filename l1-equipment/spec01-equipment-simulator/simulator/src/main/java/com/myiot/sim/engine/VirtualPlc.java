package com.myiot.sim.engine;

import com.myiot.contracts.CommandArea;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.TagType;
import com.myiot.sim.command.CmdField;
import com.myiot.sim.command.CommandLogEntry;
import com.myiot.sim.command.CommandProcessor;
import com.myiot.sim.config.SimConfig;
import com.myiot.sim.expr.Expr;
import com.myiot.sim.fault.Fault;
import com.myiot.sim.modbus.WordCodec;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 가상 PLC 1대: 태그, 명령 영역, Modbus holding register 이미지, 장애 상태.
 * OPC UA·Modbus·REST·엔진 틱이 모두 이 객체의 잠금(synchronized)으로 직렬화된다.
 */
public final class VirtualPlc implements CommandProcessor.Host {
    public static final class IllegalAddress extends RuntimeException {
        public IllegalAddress(String m) { super(m); }
    }

    public final String deviceId;
    public final String template;
    public final int opcuaPort;
    public final int namespaceIndex;
    public final int modbusPort;
    public final String commandBase;
    public final int commandModbusBase;
    private final List<String> protocols;
    private final Map<String, Map<String, Object>> protocolParams;

    private final Path csvDir;
    private final Map<String, Tag> tags = new LinkedHashMap<>();
    private final Map<Integer, Tag> byCommand = new LinkedHashMap<>();
    private final List<Tag> ordered = new ArrayList<>();   // 일반 태그 먼저, formula 나중
    private final CommandProcessor cmd;
    private final int[] hr;
    private long tick;

    private volatile boolean disconnected;
    private volatile boolean noResponse;
    private volatile long skewMs;
    private volatile long delayMs;

    private final Expr.Env env = new Expr.Env() {
        @Override public double var(String name) { return "t".equals(name) ? tick * Model.DT : Double.NaN; }

        @Override public double tag(String name) { return tagValue(name); }
    };

    public VirtualPlc(SimConfig.ResolvedPlc def, long seed, Path csvDir) {
        this.deviceId = def.deviceId();
        this.template = def.template();
        this.opcuaPort = def.opcuaPort();
        this.namespaceIndex = def.namespaceIndex();
        this.modbusPort = def.modbusPort();
        this.commandBase = def.commandBase();
        this.commandModbusBase = def.commandModbusBase();
        this.protocols = def.protocols() == null ? SimConfig.DEFAULT_PROTOCOLS : List.copyOf(def.protocols());
        this.protocolParams = def.params() == null ? Map.of() : def.params();
        this.csvDir = csvDir;

        int size = commandModbusBase + CommandArea.WORDS;
        for (SimConfig.TagDef td : def.tags()) {
            if (td.name() == null || td.name().isBlank()) throw new IllegalArgumentException(deviceId + ": 이름 없는 태그");
            TagType type = TagType.of(td.type() == null ? "Float" : td.type());
            Model m;
            try {
                m = Model.of(td.model(), csvDir);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(deviceId + " " + td.name() + ": " + e.getMessage(), e);
            }
            Integer addr = type == TagType.STRING ? null : td.modbus();
            Tag t = new Tag(td.name(), type, td.unit(), addr, td.writableByCommand(), m, mix(seed, deviceId + "|" + td.name()));
            if (tags.put(t.name, t) != null) throw new IllegalArgumentException(deviceId + ": 태그 이름 중복 " + t.name);
            if (t.writableByCommand != null && byCommand.put(t.writableByCommand, t) != null)
                throw new IllegalArgumentException(deviceId + ": 명령 번호 중복 " + t.writableByCommand);
            if (addr != null) size = Math.max(size, addr + t.words());
        }
        if (size > 65536) throw new IllegalArgumentException(deviceId + ": Modbus 주소가 65535를 넘는다");
        // 주소 겹침 검사 (명령 영역 포함)
        String[] owner = new String[size];
        for (int i = 0; i < CommandArea.WORDS; i++) owner[commandModbusBase + i] = "명령 영역";
        for (Tag t : tags.values()) {
            if (t.modbus == null) continue;
            for (int i = 0; i < t.words(); i++) {
                int a = t.modbus + i;
                if (owner[a] != null) throw new IllegalArgumentException(deviceId + ": Modbus 주소 " + a + " 겹침 (" + t.name + " ↔ " + owner[a] + ")");
                owner[a] = t.name;
            }
        }
        this.hr = new int[size];
        for (Tag t : tags.values()) if (!t.model.isFormula()) ordered.add(t);
        for (Tag t : tags.values()) if (t.model.isFormula()) ordered.add(t);

        List<CommandProcessor.Interlock> ils = new ArrayList<>();
        for (SimConfig.InterlockDef d : def.interlocks()) ils.add(new CommandProcessor.Interlock(Expr.parse(d.when()), d.nak(), d.code()));
        this.cmd = new CommandProcessor(deviceId, this, ils, def.ackDelayMs(), def.doneDelayMs());
    }

    /** seed와 이름으로 태그별 난수 씨앗을 만든다. JVM이 달라도 같은 값이다. */
    static long mix(long seed, String name) {
        long h = seed ^ 0x9E3779B97F4A7C15L;
        for (int i = 0; i < name.length(); i++) {
            h ^= name.charAt(i);
            h *= 0x100000001B3L;
            h ^= (h >>> 29);
        }
        return h;
    }

    // ---- 엔진 ----

    /** 100ms 틱 한 번. */
    public synchronized void tick(long nowMs) {
        for (Tag t : ordered) {
            t.update(tick, nowMs, env);
            encode(t);
        }
        if (tick % 10 == 0) for (Tag t : ordered) t.pushTrend(nowMs);
        cmd.advance(nowMs);
        tick++;
    }

    private void encode(Tag t) {
        if (t.modbus == null) return;
        int[] ws = WordCodec.encode(t.type, t.value);
        System.arraycopy(ws, 0, hr, t.modbus, ws.length);
    }

    private void reorder() {
        ordered.clear();
        for (Tag t : tags.values()) if (!t.model.isFormula()) ordered.add(t);
        for (Tag t : tags.values()) if (t.model.isFormula()) ordered.add(t);
    }

    // ---- 프로토콜 서버 (B16-9) ----

    /** 이 PLC를 낼 프로토콜 서버 이름 (설정 {@code protocol:}, 기본 opcua·modbus). */
    public List<String> protocols() { return protocols; }

    /** 설정 {@code params.<protocol>}. 없으면 빈 맵. */
    public Map<String, Object> protocolParams(String protocol) {
        Map<String, Object> m = protocolParams.get(protocol);
        return m == null ? Map.of() : m;
    }

    // ---- 조회 ----

    public synchronized List<String> tagNames() { return new ArrayList<>(tags.keySet()); }

    public int tagCount() { return tags.size(); }

    /** 불변 정의 조회용. 값은 {@link #read(String)}로 읽는다. */
    public synchronized Collection<Tag> tagDefs() { return new ArrayList<>(tags.values()); }

    public synchronized boolean hasTag(String name) { return tags.containsKey(name); }

    public synchronized TagSnapshot read(String name) {
        Tag t = tags.get(name);
        if (t == null) return null;
        return new TagSnapshot(t.typedValue(), t.forcedQuality == null ? Quality.GOOD : t.forcedQuality, t.sourceTsMs + skewMs);
    }

    /** 화면·API용 상세. */
    public synchronized Map<String, Object> describe(String name) {
        Tag t = tags.get(name);
        if (t == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", t.name);
        m.put("type", t.type.json());
        m.put("unit", t.unit);
        m.put("nodeId", "ns=" + namespaceIndex + ";s=" + t.name);
        m.put("modbus", t.modbus);
        m.put("words", t.modbus == null ? null : t.words());
        m.put("value", jsonValue(t.typedValue()));
        m.put("quality", (t.forcedQuality == null ? Quality.GOOD : t.forcedQuality).name());
        m.put("sourceTimestamp", java.time.Instant.ofEpochMilli(t.sourceTsMs + skewMs));
        m.put("model", t.model.spec());
        m.put("manual", t.manual);
        m.put("frozen", t.frozen);
        m.put("burst", t.burst);
        m.put("writableByCommand", t.writableByCommand);
        return m;
    }

    private static Object jsonValue(Object v) {
        if (v instanceof Float f) return f.isNaN() || f.isInfinite() ? null : Double.valueOf(Float.toString(f));
        if (v instanceof Double d) return d.isNaN() || d.isInfinite() ? null : d;
        return v;
    }

    /** 60초 추세 (1초 간격, 오래된 것부터). */
    public synchronized List<double[]> trend(String name) {
        Tag t = tags.get(name);
        if (t == null) return null;
        List<double[]> out = new ArrayList<>(t.trendN);
        int start = (t.trendPos - t.trendN + Tag.TREND_POINTS) % Tag.TREND_POINTS;
        for (int i = 0; i < t.trendN; i++) {
            int k = (start + i) % Tag.TREND_POINTS;
            out.add(new double[] {t.trendT[k], t.trendV[k]});
        }
        return out;
    }

    // ---- 변경 ----

    /** 모델 변경 (PUT .../model). 값 직접 지정은 풀린다. */
    public synchronized void setModel(String name, Map<String, Object> spec) {
        Tag t = need(name);
        t.setModel(Model.of(spec, csvDir), tick);
        reorder();
    }

    /** 값 직접 지정 (모델 일시 정지). OPC UA·Modbus 쓰기도 이것이다. */
    public synchronized void setManual(String name, Object value, long nowMs) {
        Tag t = need(name);
        applyManual(t, value, nowMs);
    }

    private void applyManual(Tag t, Object value, long nowMs) {
        double v;
        String s = null;
        if (value instanceof Number n) v = n.doubleValue();
        else if (value instanceof Boolean b) v = b ? 1 : 0;
        else if (value == null) throw new IllegalArgumentException("value 없음");
        else if (t.type == TagType.STRING) { v = 0; s = value.toString(); }
        else {
            String str = value.toString().trim();
            if (str.equalsIgnoreCase("true")) v = 1;
            else if (str.equalsIgnoreCase("false")) v = 0;
            else {
                try { v = Double.parseDouble(str); } catch (NumberFormatException e) { throw new IllegalArgumentException("숫자가 아니다: " + str); }
            }
        }
        t.manual = true;
        t.manualValue = v;
        t.manualText = s != null ? s : value.toString();
        if (!t.frozen) {
            t.value = Tag.coerce(t.type, v);
            t.text = t.manualText;
            t.sourceTsMs = nowMs;
            encode(t);
        }
    }

    /** 값 직접 지정을 풀고 모델을 다시 돌린다. */
    public synchronized void releaseManual(String name) { need(name).manual = false; }

    private Tag need(String name) {
        Tag t = tags.get(name);
        if (t == null) throw new java.util.NoSuchElementException(deviceId + ": 태그가 없다: " + name);
        return t;
    }

    // ---- 명령 영역 ----

    public synchronized Object readCmd(CmdField f, long nowMs) { return cmd.readField(f, nowMs); }

    public synchronized void writeCmd(CmdField f, Object v, long nowMs) { cmd.writeField(f, v, nowMs); }

    public synchronized int[] cmdWords(long nowMs) { return cmd.snapshot(nowMs); }

    public synchronized List<CommandLogEntry> commandLog() { return cmd.log(); }

    public void setCommandListener(java.util.function.Consumer<CommandLogEntry> l) { cmd.setListener(l); }

    @Override public double tagValue(String name) {
        Tag t = tags.get(name);
        return t == null ? Double.NaN : t.value;
    }

    @Override public String commandTarget(int code) {
        Tag t = byCommand.get(code);
        return t == null ? null : t.name;
    }

    /** 명령 수락 후 값을 대상 태그에 적용한다. 모델을 그 값의 constant로 바꾼다. */
    @Override public double apply(int code, double value, long nowMs) {
        Tag t = byCommand.get(code);
        t.setModel(Model.constant(value), tick);
        reorder();
        t.value = Tag.coerce(t.type, value);
        t.text = null;
        t.sourceTsMs = nowMs;
        encode(t);
        return t.value;
    }

    // ---- Modbus holding register ----

    public int registerCount() { return hr.length; }

    public synchronized int[] readHolding(int addr, int count, long nowMs) {
        if (addr < 0 || count < 0 || addr + count > hr.length) throw new IllegalAddress("주소 범위 밖: " + addr + "+" + count);
        int[] c = cmd.snapshot(nowMs);
        System.arraycopy(c, 0, hr, commandModbusBase, c.length);
        int[] out = new int[count];
        System.arraycopy(hr, addr, out, 0, count);
        return out;
    }

    public synchronized void writeHolding(int addr, int[] words, long nowMs) {
        if (addr < 0 || addr + words.length > hr.length) throw new IllegalAddress("주소 범위 밖: " + addr + "+" + words.length);
        int end = addr + words.length;
        for (int i = 0; i < words.length; i++) {
            int a = addr + i;
            if (a >= commandModbusBase && a < commandModbusBase + CommandArea.WORDS) cmd.write(a - commandModbusBase, words[i], nowMs);
            else hr[a] = words[i] & 0xFFFF;
        }
        for (Tag t : tags.values()) {            // 쓴 범위에 걸친 태그는 값 직접 지정으로 처리
            if (t.modbus == null || t.modbus >= end || t.modbus + t.words() <= addr) continue;
            applyManual(t, WordCodec.decode(t.type, hr, t.modbus), nowMs);
        }
    }

    // ---- 장애 (스펙 01 §5) ----

    public synchronized void applyFaults(Collection<Fault> active) {
        boolean dis = false, cmdTimeout = false, noResp = false;
        long skew = 0, delay = 0;
        int reject = 0;
        double drift = 0;
        for (Tag t : tags.values()) {
            t.forcedQuality = null;
            t.frozen = false;
            t.burst = false;
        }
        for (Fault f : active) {
            if (!f.matches(deviceId)) continue;
            switch (f.kind) {
                case "disconnect" -> dis = true;
                case "noResponse" -> noResp = true;
                case "clockSkew" -> skew += f.skewMs == null ? 5000 : f.skewMs;
                case "slow" -> delay = Math.max(delay, f.delayMs == null ? 1000 : f.delayMs);
                case "cmdTimeout" -> cmdTimeout = true;
                case "cmdReject" -> reject = f.reason == null ? CommandArea.NAK_STATE : f.reason;
                case "readbackDrift" -> drift = f.drift == null ? 5.0 : f.drift;
                case "quality", "freeze", "burst" -> {
                    for (Tag t : tags.values()) {
                        if (!f.targetsTag(t.name)) continue;
                        switch (f.kind) {
                            case "quality" -> t.forcedQuality = "UNCERTAIN".equalsIgnoreCase(f.quality) ? Quality.UNCERTAIN : Quality.BAD;
                            case "freeze" -> t.frozen = true;
                            default -> t.burst = true;
                        }
                    }
                }
                default -> { }
            }
        }
        disconnected = dis;
        noResponse = noResp;
        skewMs = skew;
        delayMs = delay;
        cmd.setFaults(cmdTimeout, reject, drift);
    }

    public boolean isDisconnected() { return disconnected; }

    /** noResponse 장애: 프로토콜 서버가 접속은 두고 응답하지 않는다 (B16-9). */
    public boolean isNoResponse() { return noResponse; }

    public long skewMs() { return skewMs; }

    public long delayMs() { return delayMs; }

    /** slow 장애: 응답을 늦춘다. 잠금 밖에서 부른다. */
    public void sleepIfSlow() {
        long d = delayMs;
        if (d <= 0) return;
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

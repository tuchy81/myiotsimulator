package com.myiot.edge.link.modbus;

import com.ghgande.j2mod.modbus.facade.ModbusTCPMaster;
import com.ghgande.j2mod.modbus.procimg.Register;
import com.ghgande.j2mod.modbus.procimg.SimpleRegister;
import com.myiot.edge.cmdlink.CommandField;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.LinkContext;
import com.myiot.edge.cmdlink.LinkException;
import com.myiot.edge.cmdlink.LinkHealth;
import java.net.URI;
import java.util.Map;

/**
 * Modbus TCP 명령 영역 (v2.2 C04 ModbusPlcLink와 drivers/cmdarea를 옮김, B16-6). 필드 주소 = command.base(첫 holding register 번호)
 * + {@link CommandField#offset()} (아키텍처 §10.1 +0–+12). UINT16·BOOL은 1워드(0/1), REAL은 2워드 상위 먼저.
 * 재읽기는 태그 addr(holding register 번호)와 params.words(없으면 타입 기본)를 읽는다. 판정은 하지 않는다 (C04).
 * <p>접속: 장치 endpoint {@code tcp://host[:port]} 또는 host·port (기본 502), unitId (기본 1), timeoutMs (기본 2000).
 * host·port·unitId는 장치 params(수집 드라이버와 같은 값)에서 읽고, command.params에 같은 키가 있으면 그것을 쓴다 (SPI LinkContext.deviceParams).
 */
final class ModbusCommandLink implements CommandLink {
    private final LinkContext ctx;
    private ModbusTCPMaster master;
    private int base = -1;
    private int unitId = 1;
    private volatile String reason = "not connected";
    private volatile long errors;

    ModbusCommandLink(LinkContext ctx) {
        this.ctx = ctx;
    }

    /** 장치 params 위에 command.params를 덮은 것 (같은 키는 command.params 우선). */
    static Map<String, Object> merged(LinkContext ctx) {
        Map<String, Object> m = new java.util.HashMap<>();
        if (ctx.deviceParams() != null) m.putAll(ctx.deviceParams());
        if (ctx.params() != null) m.putAll(ctx.params());
        return m;
    }

    /** 필드의 holding register 번호. */
    static int address(int base, CommandField f) {
        return base + f.offset();
    }

    private LinkException fail(String r, String msg, Throwable cause) {
        errors++;
        reason = r;
        return new LinkException(r, msg, cause);
    }

    @Override
    public synchronized void connect() throws LinkException {
        Map<String, Object> p = merged(ctx);
        try {
            base = Integer.parseInt(String.valueOf(ctx.commandBase()).trim());
        } catch (NumberFormatException e) {
            throw fail("config", "command.base must be a holding register number: " + ctx.commandBase(), e);
        }
        if (base < 0 || base + CommandField.WORDS > 65536) throw fail("config", "command.base out of range: " + base, null);
        String host = p.get("host") == null ? null : String.valueOf(p.get("host"));
        int port = p.get("port") instanceof Number n ? n.intValue() : 502;
        if (host == null) {
            String ep = ctx.endpoint();
            if (ep == null) throw fail("config", "endpoint (tcp://host:port) or params.host required", null);
            try {
                URI u = URI.create(ep.contains("://") ? ep : "tcp://" + ep);
                host = u.getHost();
                if (u.getPort() > 0) port = u.getPort();
            } catch (IllegalArgumentException e) {
                throw fail("config", "endpoint invalid: " + ep, e);
            }
            if (host == null) throw fail("config", "endpoint invalid: " + ep, null);
        }
        unitId = p.get("unitId") instanceof Number n ? n.intValue() : 1;
        int timeout = p.get("timeoutMs") instanceof Number n ? n.intValue() : 2000;
        close();
        ModbusTCPMaster m = new ModbusTCPMaster(host, port, timeout, false);
        try {
            m.connect();
        } catch (Exception e) {
            try {
                m.disconnect();
            } catch (Exception ignored) {
                // 붙지 않았다
            }
            throw fail(e instanceof java.net.ConnectException ? "refused" : "connect", host + ":" + port + ": " + e.getMessage(), e);
        }
        master = m;
        reason = null;
        ctx.log().info("Modbus command area " + host + ":" + port + " unit " + unitId + " base " + base + " connected");
    }

    private ModbusTCPMaster master() throws LinkException {
        if (master == null) throw fail("state", "not connected", null);
        return master;
    }

    private int[] words(int ref, int n) throws LinkException {
        try {
            Register[] r = master().readMultipleRegisters(unitId, ref, n);
            int[] w = new int[n];
            for (int i = 0; i < n; i++) w[i] = r[i].getValue() & 0xFFFF;
            return w;
        } catch (LinkException e) {
            throw e;
        } catch (Exception e) {
            throw fail("io", "read " + ref + "+" + n + ": " + e.getMessage(), e);
        }
    }

    @Override
    public synchronized void write(CommandField f, Object value) throws LinkException {
        if (f.dir() != CommandField.Dir.WRITE) throw fail("config", f + " is written by the PLC, not by the edge", null);
        int ref = address(base, f);
        try {
            switch (f.type()) {
                case UINT16 -> master().writeSingleRegister(unitId, ref, new SimpleRegister(((Number) value).intValue() & 0xFFFF));
                case BOOL -> {
                    boolean v = value instanceof Boolean b ? b : ((Number) value).intValue() != 0;
                    master().writeSingleRegister(unitId, ref, new SimpleRegister(v ? 1 : 0));
                }
                case REAL -> {
                    int[] w = WordCodec.encodeFloat(((Number) value).floatValue());
                    master().writeMultipleRegisters(unitId, ref, new Register[] {new SimpleRegister(w[0]), new SimpleRegister(w[1])});
                }
            }
        } catch (LinkException e) {
            throw e;
        } catch (Exception e) {
            throw fail("io", "write " + f + "@" + ref + ": " + e.getMessage(), e);
        }
    }

    @Override
    public synchronized Object read(CommandField f) throws LinkException {
        if (f.dir() != CommandField.Dir.READ) throw fail("config", f + " is not a PLC-owned field", null);
        int[] w = words(address(base, f), f.words());
        return switch (f.type()) {
            case UINT16 -> w[0];
            case BOOL -> w[0] != 0;
            case REAL -> WordCodec.decode("Float", w);
        };
    }

    @Override
    public synchronized Object readTag(String tag) throws LinkException {
        LinkContext.Tag t = ctx.tags().stream().filter(x -> x.tag().equals(tag)).findFirst()
                .orElseThrow(() -> fail("config", "unknown tag " + tag, null));
        int ref;
        int n;
        try {
            ref = Integer.parseInt(String.valueOf(t.addr()).trim());
            Object pw = t.params() == null ? null : t.params().get("words");
            n = pw instanceof Number x ? x.intValue() : WordCodec.defaultWords(t.type());
        } catch (IllegalArgumentException e) {
            throw fail("config", tag + ": addr/type invalid (" + t.addr() + ", " + t.type() + "): " + e.getMessage(), e);
        }
        return WordCodec.decode(t.type(), words(ref, n));
    }

    @Override
    public LinkHealth health() {
        return new LinkHealth(master != null, reason, errors, ModbusCommandLinkFactory.VERSION);
    }

    @Override
    public synchronized void close() {
        ModbusTCPMaster m = master;
        master = null;
        if (m == null) return;
        reason = "closed";
        try {
            m.disconnect();
        } catch (Exception ignored) {
            // 이미 끊김
        }
    }
}

package com.myiot.sim.protocol;

import com.myiot.sim.command.CmdField;
import com.myiot.sim.engine.VirtualPlc;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 명령 영역 어댑터 (스펙 00 §3.3, B16-9). 필드 이름은 {@link CmdField} (HB_EDGE, CMD_SEQ, … CMD_RESULT).
 * 프로토콜 서버는 필드를 읽고 쓰기만 한다. CMD_REQ 0→1 판정, ACK·NAK·DONE, 인터록은
 * {@link com.myiot.sim.command.CommandProcessor}가 한다.
 */
public final class CommandAreaAccess {
    /** 엣지가 쓸 수 없는 필드(R)에 쓰려 했다. */
    public static final class NotWritable extends IllegalStateException {
        public NotWritable(String field) { super("명령 영역 " + field + " 는 읽기 전용이다"); }
    }

    private final VirtualPlc plc;

    public CommandAreaAccess(VirtualPlc plc) { this.plc = plc; }

    /** 필드 이름 (오프셋 순서). */
    public List<String> fields() { return Arrays.stream(CmdField.values()).map(Enum::name).toList(); }

    /** 이름으로 필드를 찾는다 (대소문자 무시). 없으면 IllegalArgumentException. */
    public static CmdField field(String name) {
        try {
            return CmdField.valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("명령 영역 필드가 아니다: " + name);
        }
    }

    public boolean writable(String name) { return field(name).edgeWritable; }

    /** UINT16은 Integer, BOOL은 Boolean, REAL은 Float. */
    public Object read(String name) { return read(field(name)); }

    public Object read(CmdField f) { return plc.readCmd(f, System.currentTimeMillis()); }

    /**
     * 엣지 쓰기. 값은 Number, Boolean, 또는 그 문자열 ("1", "true", "250.5").
     * R 필드면 {@link NotWritable}. 조용히 무시하는 Modbus 블록 쓰기는 {@link VirtualPlc#writeHolding}을 쓴다.
     */
    public void write(String name, Object value) { write(field(name), value); }

    public void write(CmdField f, Object value) {
        if (!f.edgeWritable) throw new NotWritable(f.name());
        plc.writeCmd(f, coerce(f, value), System.currentTimeMillis());
    }

    /** 명령 영역 13워드 스냅샷 (오프셋 0부터). */
    public int[] words() { return plc.cmdWords(System.currentTimeMillis()); }

    private static Object coerce(CmdField f, Object v) {
        if (v == null) throw new IllegalArgumentException(f.name() + ": 값이 없다");
        if (v instanceof Number || v instanceof Boolean) return v;
        String s = v.toString().trim();
        if (f.kind == CmdField.Kind.BOOL && (s.equalsIgnoreCase("true") || s.equalsIgnoreCase("false"))) return Boolean.parseBoolean(s);
        try {
            return f.kind == CmdField.Kind.REAL ? (Object) Float.parseFloat(s) : (Object) Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(f.name() + ": 숫자가 아니다: " + s);
        }
    }
}

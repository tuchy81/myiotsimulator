package com.myiot.edge.link.demo;

import com.myiot.edge.cmdlink.CommandField;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.LinkContext;
import com.myiot.edge.cmdlink.LinkException;
import com.myiot.edge.cmdlink.LinkHealth;
import java.util.Map;

/**
 * demo 명령 링크: 필드 I/O를 메모리 안 {@link DemoArea}에 한다 (B16-4). 판정·순서·시간 초과·재시도는 C04가 한다 — 링크는 부르는 대로
 * 필드 하나를 쓰거나 읽기만 한다. 실제 프로토콜 링크는 write/read/readTag의 몸통만 프로토콜 I/O로 바꾸면 된다.
 * <p>설정 (스키마 schema/connector.schema.json): endpoint {@code demo://이름}, base(아무 문자열, demo는 쓰지 않음),
 * params {@code target}(명령이 바꾸는 태그, 기본 첫 태그), {@code ackDelayMs}, {@code doneDelayMs}, {@code fault}, {@code nakReason},
 * {@code drift}, {@code min}, {@code max}, {@code initial}(태그 초기값). C04 공통 params(ackTimeoutMs, doneTimeoutMs, readbackTolerance)는 링크가 무시한다.
 */
final class DemoCommandLink implements CommandLink {
    private final LinkContext ctx;
    private DemoArea area;
    private long errors;
    private String reason = "not connected";

    DemoCommandLink(LinkContext ctx) {
        this.ctx = ctx;
    }

    @Override
    public void connect() throws LinkException {
        String ep = ctx.endpoint();
        if (ep == null || !ep.startsWith("demo://") || ep.length() <= "demo://".length()) throw fail("config", "endpoint must be demo://<name>: " + ep);
        if (ctx.commandBase() == null || ctx.commandBase().isBlank()) throw fail("config", "command.base missing");
        Map<String, Object> p = ctx.params() == null ? Map.of() : ctx.params();
        String target = str(p.get("target"), ctx.tags().isEmpty() ? null : ctx.tags().get(0).tag());
        if (target != null && ctx.tags().stream().noneMatch(t -> t.tag().equals(target))) throw fail("config", "params.target " + target + " is not a device tag");
        DemoArea a = DemoArea.of(ep);
        a.configure(new DemoArea.Config(num(p.get("ackDelayMs"), 100).longValue(), num(p.get("doneDelayMs"), 300).longValue(),
                str(p.get("fault"), "none"), num(p.get("nakReason"), 3).intValue(), num(p.get("drift"), 3.0).doubleValue(), target,
                p.get("min") instanceof Number n ? n.doubleValue() : null, p.get("max") instanceof Number n ? n.doubleValue() : null));
        double initial = num(p.get("initial"), 0).doubleValue();
        for (LinkContext.Tag t : ctx.tags()) a.tags.putIfAbsent(t.tag(), initial);
        area = a;
        reason = null;
        ctx.log().info("demo command area " + ep + " connected (target " + target + ")");
    }

    private LinkException fail(String r, String msg) {
        errors++;
        reason = r;
        return new LinkException(r, msg);
    }

    private DemoArea area() throws LinkException {
        if (area == null) throw fail("state", "not connected");
        return area;
    }

    @Override
    public void write(CommandField field, Object value) throws LinkException {
        if (field.dir() != CommandField.Dir.WRITE) throw fail("config", field + " is written by the PLC, not by the edge");
        Object v = switch (field.type()) {
            case UINT16 -> value instanceof Number n ? (Object) (n.intValue() & 0xFFFF) : null;
            case REAL -> value instanceof Number n ? (Object) n.floatValue() : null;
            case BOOL -> value instanceof Boolean b ? b : value instanceof Number n ? (Object) (n.intValue() != 0) : null;
        };
        if (v == null) throw fail("type", field + ": bad value " + value);
        area().write(field, v);
    }

    @Override
    public Object read(CommandField field) throws LinkException {
        return area().read(field);
    }

    @Override
    public Object readTag(String tag) throws LinkException {
        Double v = area().tag(tag);
        if (v == null) throw fail("config", "unknown tag " + tag);
        return v;
    }

    @Override
    public LinkHealth health() {
        return new LinkHealth(area != null, reason, errors, DemoCommandLinkFactory.VERSION);
    }

    @Override
    public void close() {
        area = null;
        reason = "closed";
    }

    private static Number num(Object v, Number def) {
        if (v instanceof Number n) return n;
        if (v instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    private static String str(Object v, String def) {
        return v == null ? def : String.valueOf(v);
    }
}

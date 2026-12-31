package com.myiot.edge.cmd;

import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.edge.cmdlink.CommandField;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.LinkContext;
import com.myiot.edge.cmdlink.LinkException;
import com.myiot.edge.cmdlink.LinkHealth;
import com.myiot.edge.cmdlink.LinkLogger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 장치 1대의 명령 링크 (INTERFACES-v2.3 §4). command.link 팩토리로 {@link CommandLink}를 만들어 연결을 유지하고 HB_EDGE를 올린다.
 * 하트비트 스레드와 명령 실행 스레드가 함께 쓰므로 호출 단위로 직렬화한다 (SPI: 한 링크 인스턴스를 동시에 부르지 않는다).
 * 핸드셰이크 전체를 잠그지 않는 것은 v2.2와 같다 — 명령 중에도 HB_EDGE가 1초마다 올라가야 PLC가 NAK 9를 내지 않는다.
 * 통신 오류가 나면 연결을 버리고 다음 하트비트 때 다시 붙는다.
 */
final class DeviceLink {
    private static final Logger log = LoggerFactory.getLogger(DeviceLink.class);

    final EdgeConfig.Device cfg;
    /** null이면 링크 팩이 올라오지 않았다. */
    final LinkRegistry.Entry entry;
    private final Path workDir;
    private CommandLink link;
    private final CommandLink guarded = new Guarded();
    private int hb;
    private volatile String reason;
    final AtomicLong errCnt = new AtomicLong();

    DeviceLink(EdgeConfig.Device cfg, LinkRegistry.Entry entry, Path workDir) {
        this.cfg = cfg;
        this.entry = entry;
        this.workDir = workDir;
        this.reason = entry == null ? "link " + cfg.command().link() + " not loaded" : "not connected";
    }

    String linkName() {
        return cfg.command().link();
    }

    synchronized boolean connected() {
        return link != null;
    }

    String reason() {
        return reason;
    }

    /** 연결된 링크 (호출 단위 직렬화). 연결이 없으면 null. */
    synchronized CommandLink current() {
        return link == null ? null : guarded;
    }

    /** 1초마다: 연결이 없으면 붙고, HB_EDGE를 쓴다 (아키텍처 §10.1, S3-40: C04가 멈추면 HB_EDGE가 멈춘다). */
    void heartbeat() {
        if (entry == null) return;
        synchronized (this) {
            ClassLoader prev = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(entry.loader());
            try {
                if (link == null) {
                    CommandLink l = entry.factory().create(context());
                    try {
                        l.connect();
                    } catch (LinkException | RuntimeException e) {
                        closeQuietly(l);
                        throw e;
                    }
                    link = l;
                    reason = null;
                    log.info("{} command link {} connected", cfg.deviceId(), linkName());
                }
                hb = (hb + 1) & 0xFFFF;
                link.write(CommandField.HB_EDGE, hb);
            } catch (Exception e) {
                if (link != null) log.warn("{} command link {} lost: {}", cfg.deviceId(), linkName(), e.toString());
                else log.debug("{} command link {} connect failed: {}", cfg.deviceId(), linkName(), e.toString());
                drop(e);
            } finally {
                Thread.currentThread().setContextClassLoader(prev);
            }
        }
    }

    /** 통신 오류: 연결을 버린다 (다음 하트비트 때 다시 붙는다). */
    synchronized void drop(Exception e) {
        errCnt.incrementAndGet();
        reason = e instanceof LinkException le ? le.reason() + ": " + le.getMessage() : String.valueOf(e);
        if (link != null) closeQuietly(link);
        link = null;
    }

    synchronized void close() {
        if (link != null) closeQuietly(link);
        link = null;
    }

    private void closeQuietly(CommandLink l) {
        ClassLoader prev = Thread.currentThread().getContextClassLoader();
        if (entry != null) Thread.currentThread().setContextClassLoader(entry.loader());
        try {
            l.close();
        } catch (RuntimeException ignored) {
            // 닫는 중 오류는 무시
        } finally {
            Thread.currentThread().setContextClassLoader(prev);
        }
    }

    synchronized LinkHealth health() {
        return link == null ? null : link.health();
    }

    /** 장치 설정 → LinkContext (계약 2.0: endpoint, command.base·params, 장치 params, 재읽기용 태그). */
    LinkContext context() {
        List<LinkContext.Tag> tags = new ArrayList<>();
        if (cfg.tags() != null) for (EdgeConfig.Tag t : cfg.tags())
            tags.add(new LinkContext.Tag(t.tag(), t.type(), t.addr(), t.params() == null ? Map.of() : Map.copyOf(t.params())));
        Map<String, Object> params = cfg.command().params() == null ? Map.of() : Map.copyOf(cfg.command().params());
        Map<String, Object> deviceParams = cfg.params() == null ? Map.of() : Map.copyOf(cfg.params());
        List<LinkContext.Tag> tl = List.copyOf(tags);
        String dev = cfg.deviceId();
        LinkLogger ll = new LinkLogger() {
            @Override
            public void info(String msg) { log.info("{} [{}] {}", dev, linkName(), msg); }

            @Override
            public void warn(String msg, Throwable t) { log.warn("{} [{}] {}", dev, linkName(), msg, t); }

            @Override
            public void debug(String msg) { log.debug("{} [{}] {}", dev, linkName(), msg); }
        };
        return new LinkContext() {
            @Override
            public String deviceId() { return dev; }

            @Override
            public String endpoint() { return cfg.endpoint(); }

            @Override
            public String commandBase() { return cfg.command().base(); }

            @Override
            public Map<String, Object> params() { return params; }

            @Override
            public Map<String, Object> deviceParams() { return deviceParams; }

            @Override
            public List<Tag> tags() { return tl; }

            @Override
            public Path workDir() { return workDir; }

            @Override
            public LinkLogger log() { return ll; }
        };
    }

    /** 호출마다 장치 잠금을 잡고, 링크 클래스 로더를 스레드 컨텍스트 로더로 둔다. */
    private final class Guarded implements CommandLink {
        private <T> T call(Call<T> c) throws LinkException {
            synchronized (DeviceLink.this) {
                if (link == null) throw new LinkException("state", "command link of " + cfg.deviceId() + " is not connected");
                ClassLoader prev = Thread.currentThread().getContextClassLoader();
                Thread.currentThread().setContextClassLoader(entry.loader());
                try {
                    return c.run(link);
                } catch (RuntimeException e) {
                    throw new LinkException("link-error", String.valueOf(e), e); // 링크 버그도 통신 오류처럼 다룬다
                } finally {
                    Thread.currentThread().setContextClassLoader(prev);
                }
            }
        }

        @Override
        public void connect() { }

        @Override
        public void write(CommandField field, Object value) throws LinkException {
            call(l -> {
                l.write(field, value);
                return null;
            });
        }

        @Override
        public Object read(CommandField field) throws LinkException {
            return call(l -> l.read(field));
        }

        @Override
        public Object readTag(String tag) throws LinkException {
            return call(l -> l.readTag(tag));
        }

        @Override
        public LinkHealth health() {
            return DeviceLink.this.health();
        }

        @Override
        public void close() { }
    }

    @FunctionalInterface
    private interface Call<T> {
        T run(CommandLink l) throws LinkException;
    }
}

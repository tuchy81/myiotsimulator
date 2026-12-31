package com.myiot.edge.driver.demo;

import com.myiot.edge.spi.CollectorDriver;
import com.myiot.edge.spi.DriverContext;
import com.myiot.edge.spi.DriverException;
import com.myiot.edge.spi.DriverHealth;
import com.myiot.edge.spi.Params;
import com.myiot.edge.spi.TagDescriptor;
import com.myiot.edge.spi.TagSample;
import java.util.ArrayList;
import java.util.List;

/**
 * 예제 드라이버 (수집 SPI 2, 읽기 전용): 태그의 addr로 값의 종류를 고른다 (sine | counter | toggle | 그 밖은 상수 0).
 * 장치 params: amplitude(기본 10.0), periodSec(기본 60), failConnect(시험용). 키와 표기는 schema/connector.schema.json이 정한다.
 * 드라이버가 지켜야 할 것: 로컬 버스·JSON을 만들지 않는다(호스트 몫), 연결 오류는 DriverException, 태그 오류는 BAD 품질,
 * close()에서 스레드·소켓을 모두 닫는다, 금지 API(프로세스 실행, 네이티브 로드, 서버 소켓, System.exit, setAccessible)를 쓰지 않는다.
 */
final class DemoDriver implements CollectorDriver {
    private final DriverContext ctx;
    private final double amplitude;
    private final double periodMs;
    private long counter;
    private boolean connected;
    private long errors;

    DemoDriver(DriverContext ctx) throws DriverException {
        this.ctx = ctx;
        this.amplitude = Params.number(ctx.params(), "amplitude", 10.0);
        this.periodMs = Params.number(ctx.params(), "periodSec", 60.0) * 1000.0;
    }

    @Override
    public void connect() throws DriverException {
        if (Params.bool(ctx.params(), "failConnect", false)) throw new DriverException("refused", "demo: failConnect=true");
        connected = true;
        ctx.log().info("demo driver connected");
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
        if (!connected) throw new DriverException("state", "not connected");
        long now = System.currentTimeMillis();
        counter++;
        List<TagSample> out = new ArrayList<>();
        for (DriverContext.TagConfig t : ctx.tags()) {
            String kind = t.addr() == null ? "" : t.addr();
            Object v = switch (kind) {
                case "sine" -> amplitude * Math.sin(2 * Math.PI * (now % (long) periodMs) / periodMs);
                case "counter" -> counter;
                case "toggle" -> (counter % 2) == 0;
                default -> 0;
            };
            out.add(new TagSample(t.tag(), v, "GOOD", now));
        }
        return out;
    }

    @Override
    public DriverHealth health() {
        return new DriverHealth(connected, connected ? null : "not connected", errors, DemoDriverFactory.VERSION);
    }

    @Override
    public void close() {
        connected = false;
    }
}

package com.myiot.edge.link.demo;

import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.CommandLinkFactory;
import com.myiot.edge.cmdlink.LinkContext;

/**
 * 명령 링크 예제 팩 demo의 진입점 (B16-4, B16-6). META-INF/services/com.myiot.edge.cmdlink.CommandLinkFactory로 등록한다.
 * 새 명령 링크는 이 모듈을 복사해서 시작한다: name()·cmdlink.yaml name을 바꾸고 {@link DemoCommandLink}를 프로토콜 I/O로 바꾼다.
 */
public final class DemoCommandLinkFactory implements CommandLinkFactory {
    public static final String NAME = "demo";
    public static final String VERSION = "2.0.1";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String spiVersion() {
        return SPI_VERSION;
    }

    @Override
    public CommandLink create(LinkContext ctx) {
        return new DemoCommandLink(ctx);
    }
}

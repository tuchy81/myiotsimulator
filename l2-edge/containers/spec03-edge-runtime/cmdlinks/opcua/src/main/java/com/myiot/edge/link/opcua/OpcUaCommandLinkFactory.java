package com.myiot.edge.link.opcua;

import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.CommandLinkFactory;
import com.myiot.edge.cmdlink.LinkContext;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.milo.opcua.stack.core.Stack;

/** 공식 명령 링크 팩 opcua의 진입점 (B16-6). 명령 영역이 있는 장치 1대당 {@link OpcUaCommandLink} 1개. */
public final class OpcUaCommandLinkFactory implements CommandLinkFactory {
    public static final String NAME = "opcua";
    public static final String VERSION = "2.0.1";

    /** Milo는 이벤트 루프·타이머를 정적으로 공유한다. 마지막 클라이언트가 닫히면 풀어 close() 뒤 스레드가 남지 않게 한다. */
    static final AtomicInteger CLIENTS = new AtomicInteger();

    static void acquire() {
        CLIENTS.incrementAndGet();
    }

    static void release() {
        if (CLIENTS.decrementAndGet() <= 0) {
            CLIENTS.set(0);
            try {
                Stack.releaseSharedResources(2, TimeUnit.SECONDS);
            } catch (RuntimeException ignored) {
                // 이미 풀렸다
            }
        }
    }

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
        return new OpcUaCommandLink(ctx);
    }
}

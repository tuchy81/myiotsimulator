package com.myiot.edge.cmdlink;

/**
 * 명령 링크 팩의 진입점 (B16-4). META-INF/services/com.myiot.edge.cmdlink.CommandLinkFactory로 등록한다.
 * C04만 명령 링크를 올린다. 수집 드라이버는 PLC에 쓰지 않는다.
 */
public interface CommandLinkFactory {
    String SPI_VERSION = "1";

    /** cmdlink.yaml의 name과 같아야 한다. */
    String name();

    /** "1". */
    String spiVersion();

    /** 명령 영역이 있는 장치 1대당 1개. */
    CommandLink create(LinkContext ctx);
}

package com.myiot.edge.spi;

import java.util.List;
import java.util.Map;

/**
 * 장치 1대의 설정 (엣지 설정의 devices[] 항목을 호스트가 옮겨 준 것). 드라이버 고유 항목은 params에 있다.
 * 표준 항목: endpoint, host, port, unitId, scanIntervalMs.
 */
public interface DriverContext {
    String deviceId();

    String endpoint();

    String host();

    Integer port();

    Integer unitId();

    int scanIntervalMs();

    List<TagConfig> tags();

    Map<String, Object> params();

    /** 명령 영역 베이스 (command.base). 쓰기 허용 장치가 아니면 null. */
    String commandBase();

    /** 드라이버가 쓸 수 있는 유일한 경로 (tmpfs). */
    java.nio.file.Path workDir();

    DriverLogger log();

    /** 엣지 설정의 태그 1개. address는 정수 주소(Modbus 등), addr은 드라이버 고유 주소 표기. */
    record TagConfig(String tag, String type, String engUnit, String nodeId, Integer address, Integer words,
                     String field, String addr, Map<String, Object> params) {}
}

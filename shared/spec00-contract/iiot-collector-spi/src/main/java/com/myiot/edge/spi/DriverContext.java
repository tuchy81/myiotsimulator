package com.myiot.edge.spi;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 장치 1대의 설정 (엣지 설정 devices[] 항목, 계약 2.0 정규형). 공통 항목은 endpoint·scanIntervalMs·tags뿐이고
 * 프로토콜 고유 값은 모두 params(장치)와 TagConfig.addr·params(태그)에 있다. 키와 표기는 팩의 connector.schema.json이 정한다.
 */
public interface DriverContext {
    String deviceId();

    /** 접속 주소 1개 (형식은 드라이버가 정한다. 예: opc.tcp://10.0.0.1:4840, tcp://10.0.0.2:502). 없으면 null. */
    String endpoint();

    int scanIntervalMs();

    /** 드라이버 고유 장치 설정. 읽기 전용. 값 꺼내기는 {@link Params}. */
    Map<String, Object> params();

    List<TagConfig> tags();

    /** 드라이버가 쓸 수 있는 유일한 경로 (tmpfs). */
    Path workDir();

    DriverLogger log();

    /** 태그 1개. addr는 태그 주소 1개 (표기는 드라이버가 정함), params는 태그별 드라이버 고유 값. */
    record TagConfig(String tag, String type, String engUnit, String addr, Map<String, Object> params) {}
}

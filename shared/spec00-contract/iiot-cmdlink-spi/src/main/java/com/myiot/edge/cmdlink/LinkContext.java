package com.myiot.edge.cmdlink;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** 장치 1대의 명령 링크 설정 (계약 2.0: 장치 endpoint, command.base·params, 재읽기용 태그). */
public interface LinkContext {
    String deviceId();

    /** 장치 접속 주소 (수집 드라이버와 같은 값). */
    String endpoint();

    /** 명령 영역 베이스 (command.base). 표기는 링크가 정한다. */
    String commandBase();

    /** command.params (링크 고유 명령 설정). 키는 팩의 connector.schema.json이 정한다. */
    Map<String, Object> params();

    /**
     * 장치 params (수집 드라이버와 같은 값, 읽기 전용). 접속에 필요한 값(예: Modbus unitId)을 command.params에 다시 적지 않게 한다.
     * 같은 키가 둘 다 있으면 링크는 command.params를 우선한다.
     */
    Map<String, Object> deviceParams();

    /** 재읽기에 쓸 장치 태그 (tag, type, addr, params). */
    List<Tag> tags();

    Path workDir();

    LinkLogger log();

    record Tag(String tag, String type, String addr, Map<String, Object> params) {}
}

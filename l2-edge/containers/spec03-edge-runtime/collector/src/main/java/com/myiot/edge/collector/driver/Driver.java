package com.myiot.edge.collector.driver;

import com.myiot.contracts.payload.LocalTagValue;
import java.util.List;

/**
 * 설비 프로토콜 드라이버 (스펙 03 §5.2). 장치 하나에 인스턴스 하나다.
 * collect()는 태그 단위 오류를 quality BAD로 돌려주고, 연결 수준 오류만 예외로 던진다.
 */
public interface Driver extends AutoCloseable {
    void connect() throws Exception;

    /** 한 수집 주기에 얻은 값. 구독형은 그 사이 들어온 알림만 돌려준다. ts는 엣지 수신 시각이다 (아키텍처 O21). */
    List<LocalTagValue> collect() throws Exception;

    @Override
    void close();
}

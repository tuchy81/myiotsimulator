package com.myiot.edge.cmdlink;

/**
 * 프로토콜 하나의 명령 영역 필드 읽기·쓰기 (B16-4). <b>판정하지 않는다.</b>
 * 서명·대상·만료·중복·화이트리스트·스위치·사전조건(G4), 핸드셰이크 순서·시간 초과·재읽기 판정, HB_EDGE 주기, 장치별 직렬 실행은 모두 C04가 한다.
 * 링크는 C04가 부르는 대로 필드 하나를 쓰거나 읽기만 한다. 필드의 PLC 주소(base + 오프셋 → 프로토콜 주소)는 링크가 계산한다.
 * C04는 한 링크 인스턴스에 대한 호출이 <b>겹치지 않게</b> 잠금으로 직렬화한다 (장치 작업 스레드와 HB_EDGE 주기 스레드가 번갈아 부를 수 있어 호출 스레드는 다를 수 있다).
 * 링크는 스레드 안전할 필요가 없지만 스레드 지역 상태에 기대면 안 된다. close()에서 스레드·소켓을 모두 닫는다.
 */
public interface CommandLink extends AutoCloseable {
    void connect() throws LinkException;

    /** 쓰기 필드(HB_EDGE, CMD_SEQ, CMD_CODE, CMD_VALUE, CMD_REQ) 하나를 쓴다. value 타입은 {@link CommandField#type()}. */
    void write(CommandField field, Object value) throws LinkException;

    /** 읽기 필드(HB_PLC, CMD_ACK, CMD_NAK, CMD_REASON, CMD_DONE, CMD_RESULT) 하나를 읽는다. */
    Object read(CommandField field) throws LinkException;

    /** 재읽기: 장치 태그의 현재값. 태그의 addr·type은 {@link LinkContext#tags()}. */
    Object readTag(String tag) throws LinkException;

    LinkHealth health();

    @Override
    void close();
}

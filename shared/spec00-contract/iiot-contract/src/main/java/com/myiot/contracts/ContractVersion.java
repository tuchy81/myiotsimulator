package com.myiot.contracts;

/** 계약 버전. 호환되지 않는 변경은 메이저를 올린다. */
public final class ContractVersion {
    public static final String CURRENT = "1.1";
    /** N, N-1 동시 지원 (아키텍처 §13). 1.1 = 데이터 ack·jid(B02), 드라이버 팩·쓰기 대행(B05), 등록 꾸러미·상태 파일(B14). */
    public static final java.util.List<String> SUPPORTED = java.util.List.of("1.0", "1.1");

    public static boolean isSupported(String v) { return v != null && SUPPORTED.contains(v); }

    private ContractVersion() {}
}

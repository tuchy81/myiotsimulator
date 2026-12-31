package com.myiot.contracts;

/** 계약 버전. 호환되지 않는 변경은 메이저를 올린다. */
public final class ContractVersion {
    public static final String CURRENT = "2.0";
    /**
     * 지원 버전. 2.0은 B16(옛 장치·태그 필드 제거, 명령 링크 분리)으로 호환이 깨진 판이다.
     * 아키텍처 §13의 N, N-1 동시 지원은 이 전환에 한해 적용하지 않는다 (B16 D-1a): 1.x와 섞어 쓰지 않고 일괄 전환한다.
     */
    public static final java.util.List<String> SUPPORTED = java.util.List.of("2.0");

    public static boolean isSupported(String v) { return v != null && SUPPORTED.contains(v); }

    private ContractVersion() {}
}

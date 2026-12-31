package com.myiot.contracts.driver;

import java.util.List;

/**
 * 수집 드라이버 팩의 driver.yaml (계약 2.0, B16-5). 수집 드라이버는 읽기 전용이라 권한(capabilities) 항목이 없다.
 * YAML 키 "native"는 Java 예약어라 nativeLibs로 읽는다 ({@link DriverManifestValidator#parse}).
 */
public record DriverManifest(String apiVersion, String kind, String name, String version, String spiVersion,
                             String minHostVer, String maker, String mode, List<Egress> egress, Resources resources,
                             Boolean nativeLibs, Review review) {
    public static final String API_VERSION = "iiot/v2";
    public static final String KIND = "EdgeDriver";
    public static final String SPI_VERSION = "2";
    public static final double MAX_CPUS = 1.0;
    public static final long MAX_MEMORY_BYTES = 1024L * 1024 * 1024;

    public record Egress(String proto, Integer port) {}

    public record Resources(String cpus, String memory) {}

    /** id: 검수 번호. reviewers: 코드 리뷰 인원 (수집 드라이버 1 이상, 명령 링크 2 이상). */
    public record Review(String id, Integer reviewers) {}
}

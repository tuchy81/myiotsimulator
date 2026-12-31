package com.myiot.contracts.driver;

import java.util.List;

/** 드라이버 팩의 driver.yaml (B05 (3), IF-6 추가, 계약 1.1). */
public record DriverManifest(String apiVersion, String kind, String name, String version, String spiVersion,
                             String minHostVer, String maker, String mode, List<String> capabilities,
                             List<Egress> egress, Resources resources, Boolean nativeLibs, Review review) {
    public static final String API_VERSION = "iiot/v1";
    public static final String KIND = "EdgeDriver";
    public static final String SPI_VERSION = "1";
    public static final double MAX_CPUS = 1.0;
    public static final long MAX_MEMORY_BYTES = 1024L * 1024 * 1024;

    public record Egress(String proto, Integer port) {}

    public record Resources(String cpus, String memory) {}

    public record Review(String id, String level) {}

    public boolean canWrite() { return capabilities != null && capabilities.contains("write"); }
}

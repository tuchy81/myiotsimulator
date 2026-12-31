package com.myiot.contracts;

import java.util.List;

/** 번들 식별 상수 (스펙 00 §8). */
public final class BundleSpec {
    public static final String BUNDLE_REPO = "iiot/edge-bundle";
    public static final String BUNDLE_ARTIFACT_TYPE = "application/vnd.iiot.edge.bundle.v1";
    public static final List<String> RINGS = List.of("ring-5", "ring-25", "ring-100", "ring-cmd");
    public static final String CONFIG_REPO_PREFIX = "iiot/edge-config/";
    public static final String CONFIG_TAG = "current";
    public static final String CONFIG_ARTIFACT_TYPE = "application/vnd.iiot.edge.config.v1";
    public static final String CONFIG_FILE = "edge-config.yaml";
    /** .env에 쓸 수 있는 키 (스펙 00 §9). 엣지 ID는 넣지 않는다. */
    public static final List<String> ENV_KEYS = List.of("IIOT_REGISTRY", "IIOT_BROKER_URL", "COMPOSE_PROFILES",
            "IIOT_JOURNAL_RETAIN_HOURS", "IIOT_JOURNAL_REPLAY_FACTOR", "IIOT_JOURNAL_REWIND_SECONDS", "IIOT_CONTRACT_VER");
    public static final List<String> PROFILES = List.of("core", "cmd", "conn-opcua", "conn-modbus", "conn-lora");

    /** B05: 드라이버 팩 (계약 1.1). */
    public static final String DRIVER_REPO_PREFIX = "iiot/edge-driver/";
    public static final String DRIVER_ARTIFACT_TYPE = "application/vnd.iiot.edge.driver.v1";
    public static final String DRIVER_LAYER_MEDIA_TYPE = "application/vnd.iiot.edge.driver.layer.v1.tar+gzip";
    public static final String DRIVER_FILE = "driver.yaml";
    /** 드라이버 이름: 서비스 이름 collector-{name}. */
    public static final String DRIVER_NAME_REGEX = "^[a-z][a-z0-9]{1,15}$";
    /** 드라이버 서비스 이름 접두어. */
    public static final String DRIVER_SERVICE_PREFIX = "collector-";
    /** 수집 호스트 이미지 (공통 번들이 다이제스트로 고정). */
    public static final String COLLECTOR_HOST_REPO = "iiot/collector-host";
    /** 내장 3종. N-1 호환: profiles의 conn-{name}은 drivers의 {name}과 같다. */
    public static final List<String> BUILTIN_DRIVERS = List.of("opcua", "modbus", "lora");

    private BundleSpec() {}

    public static String driverRepo(String name) {
        if (name == null || !name.matches(DRIVER_NAME_REGEX)) throw new IllegalArgumentException("driver name invalid: " + name);
        return DRIVER_REPO_PREFIX + name;
    }

    public static boolean isDriverName(String name) { return name != null && name.matches(DRIVER_NAME_REGEX); }

    /** OCI 저장소 이름은 소문자만 허용한다. 엣지 ID를 소문자로 바꿔 쓴다 (iiot/edge-config/weld-edge-012). */
    public static String configRepo(String edgeNodeId) {
        return CONFIG_REPO_PREFIX + edgeNodeId.toLowerCase(java.util.Locale.ROOT);
    }
}

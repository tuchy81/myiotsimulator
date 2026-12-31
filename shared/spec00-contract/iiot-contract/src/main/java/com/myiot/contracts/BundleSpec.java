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
            "IIOT_JOURNAL_RETAIN_HOURS", "IIOT_JOURNAL_REPLAY_FACTOR", "IIOT_JOURNAL_REWIND_SECONDS", "IIOT_JOURNAL_COMMIT_MS", "IIOT_CONTRACT_VER");
    /** 계약 2.0: 수집은 drivers로만 켠다 (conn-* 프로파일 없음). 상용 SW는 vendor-* 프로파일. */
    public static final List<String> PROFILES = List.of("core", "cmd");
    /** 상용 SW가 수집을 대신하는 장치의 connector (실행 유형 B). */
    public static final String VENDOR_CONNECTOR = "vendor";

    /** B05: 드라이버 팩 (계약 1.1 도입, 2.0 유지). */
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
    /** B16-4: 명령 링크 팩. 서명은 드라이버 서명 키(D-7). 수집 드라이버 팩과는 kind·저장소로 구분한다. */
    public static final String CMDLINK_REPO_PREFIX = "iiot/edge-cmdlink/";
    public static final String CMDLINK_ARTIFACT_TYPE = "application/vnd.iiot.edge.cmdlink.v1";
    public static final String CMDLINK_LAYER_MEDIA_TYPE = "application/vnd.iiot.edge.cmdlink.layer.v1.tar+gzip";
    public static final String CMDLINK_FILE = "cmdlink.yaml";
    /** 팩 안 커넥터 스키마 (수집 드라이버·명령 링크 공통, B16-2. D-4로 필수). */
    public static final String CONNECTOR_SCHEMA_FILE = "schema/connector.schema.json";
    /** 엣지 호스트에서 명령 링크를 푸는 곳과 cmd 컨테이너 안 마운트 위치 (R13). */
    public static final String CMDLINK_HOST_DIR = "/opt/iiot/cmdlinks/";
    public static final String CMDLINK_CONTAINER_DIR = "/opt/iiot/cmdlinks/";

    private BundleSpec() {}

    public static String driverRepo(String name) {
        if (name == null || !name.matches(DRIVER_NAME_REGEX)) throw new IllegalArgumentException("driver name invalid: " + name);
        return DRIVER_REPO_PREFIX + name;
    }

    public static boolean isDriverName(String name) { return name != null && name.matches(DRIVER_NAME_REGEX); }

    public static String cmdlinkRepo(String name) {
        if (name == null || !name.matches(DRIVER_NAME_REGEX)) throw new IllegalArgumentException("command link name invalid: " + name);
        return CMDLINK_REPO_PREFIX + name;
    }

    /** OCI 저장소 이름은 소문자만 허용한다. 엣지 ID를 소문자로 바꿔 쓴다 (iiot/edge-config/weld-edge-012). */
    public static String configRepo(String edgeNodeId) {
        return CONFIG_REPO_PREFIX + edgeNodeId.toLowerCase(java.util.Locale.ROOT);
    }
}

rootProject.name = "spec03-edge-runtime"

// 스펙 00 공통 계약 라이브러리 (com.myiot:iiot-contract)
includeBuild("../../../shared/spec00-contract")

include(
    "edge-common",
    "collector",
    "uplink",
    "cmd-agent",
    "health-agent",
    "testkit",
)

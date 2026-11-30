rootProject.name = "spec04-site-stack"

// 스펙 00 공통 계약 라이브러리 (com.myiot:iiot-contract)
includeBuild("../../shared/spec00-contract")

include(
    "bridge",
    "est-proxy",
    "ext-adapter",
    "console:api",
    "testkit:edge-stub",
)

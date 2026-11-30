rootProject.name = "spec01-equipment-simulator"

// 스펙 00 공통 계약 라이브러리 (com.myiot:iiot-contract)
includeBuild("../../shared/spec00-contract")

include(
    "simulator",
)

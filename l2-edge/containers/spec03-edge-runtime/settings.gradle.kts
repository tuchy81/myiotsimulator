rootProject.name = "spec03-edge-runtime"

// 스펙 00 공통 계약 라이브러리 (com.myiot:iiot-contract) + 드라이버 SPI (com.myiot:iiot-collector-spi)
includeBuild("../../../shared/spec00-contract")

include(
    "edge-common",
    "collector-host",
    "uplink",
    "cmd-agent",
    "health-agent",
    "testkit",
    // B05 공식 드라이버 팩 (각각 driver.tar.gz를 만든다)
    "drivers:cmdarea",
    "drivers:opcua",
    "drivers:modbus",
    "drivers:lora",
    // B05 드라이버 SDK: 예제 드라이버, 적합성 시험
    "driver-sdk:example-driver",
    "driver-sdk:driver-tck",
)

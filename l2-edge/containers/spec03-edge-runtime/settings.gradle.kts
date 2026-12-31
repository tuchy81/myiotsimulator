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
    "drivers:opcua",
    "drivers:modbus",
    "drivers:lora",
    // B05 드라이버 SDK: 예제 드라이버, 적합성 시험
    "driver-sdk:example-driver",
    "driver-sdk:driver-tck",
    // B16-4 명령 링크 팩 (각각 cmdlink.tar.gz를 만든다, C04만 올린다)
    "cmdlinks:opcua",
    "cmdlinks:modbus",
    "cmdlinks:demo",
    // B16-4 명령 링크 SDK: C04 쪽 로더·중립 핸드셰이크(cmdlink-host), 적합성 시험(cmdlink-tck)
    "cmdlink-sdk:cmdlink-host",
    "cmdlink-sdk:cmdlink-tck",
)

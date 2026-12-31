// B05 드라이버 SDK 예제: 장비 없이 값을 만들어 내는 폴링형 드라이버 "demo". 새 드라이버는 이 모듈을 복사해서 시작한다.
//   gradle :driver-sdk:example-driver:driverPack   → build/driver/driver.tar.gz
//   gradle :driver-sdk:example-driver:driverTck    → 적합성 시험
plugins { `java-library` }

version = "2.0.1"

base { archivesName.set("iiot-driver-demo") }

dependencies {
    // SPI는 compileOnly: 실행 때는 수집 호스트가 준다 (팩에 넣지 않는다)
    compileOnly("com.myiot:iiot-collector-spi:1.0.0")
}

apply(from = rootProject.file("driver-sdk/driver-pack.gradle.kts"))

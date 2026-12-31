// B16-4 C04 쪽 명령 링크 공통 코드: 링크 팩 적재(격리 클래스 로더, 부모 = 명령 링크 SPI + JDK)와 프로토콜 중립 핸드셰이크.
// C04(cmd-agent)와 cmdlink-tck가 같은 코드를 쓴다 (수집 쪽 edge-common DriverLoader ↔ driver-tck와 같은 구조).
plugins { `java-library` }

base { archivesName.set("iiot-cmdlink-host") }

dependencies {
    api("com.myiot:iiot-cmdlink-spi:1.0.0")
    api("com.myiot:iiot-contract:1.0.0")
    testImplementation(platform("org.junit:junit-bom:5.10.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach { maxHeapSize = "256m" }

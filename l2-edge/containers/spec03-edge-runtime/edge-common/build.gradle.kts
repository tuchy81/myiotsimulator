plugins {
    `java-library`
    id("io.spring.dependency-management")
}

// 엣지 서비스가 함께 쓰는 것: 로컬 버스 클라이언트, 커넥터 설정 읽기, 내부 설정 API 모델,
// 드라이버 팩 적재(B05: 격리 클래스 로더, 장치 설정 → DriverContext) — 수집 호스트와 driver-tck가 같은 코드를 쓴다
dependencyManagement {
    imports { mavenBom(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES) }
}

dependencies {
    api("com.myiot:iiot-contract:1.0.0")
    api("com.myiot:iiot-collector-spi:1.0.0")
    api("com.hivemq:hivemq-mqtt-client:1.3.3")
    api("org.slf4j:slf4j-api")
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

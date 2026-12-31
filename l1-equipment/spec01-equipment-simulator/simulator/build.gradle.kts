plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

val miloVersion = "0.6.14"

// Milo 0.6은 javax.xml.bind(JAXB 2.3)를 쓴다. Spring Boot 3가 4.x(jakarta 패키지)로 올리지 않게 고정한다.
extra["jakarta-xml-bind.version"] = "2.3.3"
extra["glassfish-jaxb.version"] = "2.3.9"

dependencies {
    implementation("com.myiot:iiot-contract:1.0.0")
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310")
    // OPC UA 서버 (스펙 01 §3)
    implementation("org.eclipse.milo:sdk-server:$miloVersion")
    // 일반 MQTT 장치·LoRa LNS 흉내 (스펙 01 §7, 선택 모듈)
    implementation("org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // 시험에서는 독립 구현 클라이언트로 서버를 검증한다
    testImplementation("org.eclipse.milo:sdk-client:$miloVersion")
    testImplementation("com.ghgande:j2mod:3.2.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    maxHeapSize = "384m"
    testLogging { events("failed"); showStandardStreams = false }
}

// 프로토콜 서버 플러그인 (B16-9): PropertiesLauncher라서 LOADER_PATH(또는 -Dloader.path)의 jar도 클래스패스에 들어가고
// ServiceLoader가 그 안의 META-INF/services/com.myiot.sim.protocol.ProtocolServerFactory 를 찾는다.
tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    manifest { attributes("Main-Class" to "org.springframework.boot.loader.launch.PropertiesLauncher") }
}

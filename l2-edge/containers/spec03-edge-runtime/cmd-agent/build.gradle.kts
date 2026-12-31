plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

// C04 cmd-agent 3.0.0 (B16-4): 프로토콜 코드 없음. 명령 링크 팩(/opt/iiot/cmdlinks/{name})을 격리 클래스 로더로 올리고
// 프로토콜 중립 핸드셰이크를 돌린다 (cmdlink-host: 로더·핸드셰이크, cmdlink-tck와 같은 코드).
dependencies {
    implementation(project(":edge-common"))
    implementation(project(":cmdlink-sdk:cmdlink-host"))
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("org.xerial:sqlite-jdbc:3.46.1.0")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // 시험: 프로토콜 중립 가짜 PLC(FakePlc), 링크 팩 적재 시험용 demo 팩
    testImplementation(project(":cmdlink-sdk:cmdlink-tck"))
}

tasks.withType<Test>().configureEach {
    maxHeapSize = "256m"
    // 링크 로더 시험: demo 팩을 풀린 형태로 만들어 /opt/iiot/cmdlinks/demo 대신 쓴다
    dependsOn(":cmdlinks:demo:cmdlinkStage")
    systemProperty("iiot.demoLinkPack", project(":cmdlinks:demo").layout.buildDirectory.dir("cmdlink/pack").get().asFile.absolutePath)
}

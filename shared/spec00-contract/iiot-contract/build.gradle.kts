plugins {
    `java-library`
    id("com.google.protobuf")
}

dependencies {
    api("com.google.protobuf:protobuf-java:3.25.5")
    api("com.fasterxml.jackson.core:jackson-databind:2.17.2")
    api("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.17.2")
    // CommandField(명령 링크 SPI)와 CommandArea 오프셋이 같은지 시험한다
    testImplementation(project(":iiot-cmdlink-spi"))
    testImplementation(platform("org.junit:junit-bom:5.10.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:3.25.5" }
}

// 공용 시험 벡터 위치 (schemas/test-vectors). Go 쪽도 같은 파일을 읽는다.
tasks.withType<Test>().configureEach { systemProperty("iiot.testVectors", rootProject.file("schemas/test-vectors").absolutePath) }

plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

// C09 수집 (B09): iiot.raw.* + iiot.device.birth.* + iiot.registry.change → iiot.std / unmapped / dlq
dependencies {
    implementation(project(":hub-common"))

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

// C12 장치 상태 (B09): iiot.device.lifecycle + iiot.device.health → iiot.device.state (compact)
dependencies {
    implementation(project(":hub-common"))

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

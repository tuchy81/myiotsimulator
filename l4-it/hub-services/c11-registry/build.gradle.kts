plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

// C11 장치 레지스트리·섀도 (B09): REST, iiot.device.shadow.reported → iiot.device.shadow.desired.{site}
dependencies {
    implementation(project(":hub-common"))
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

// C13 자산·태그 레지스트리 (B09): PostgreSQL + Flyway, REST, iiot.registry.change
dependencies {
    implementation(project(":hub-common"))
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

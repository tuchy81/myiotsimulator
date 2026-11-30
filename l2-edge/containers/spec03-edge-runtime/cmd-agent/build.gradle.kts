plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

dependencies {
    implementation(project(":edge-common"))
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("com.ghgande:j2mod:3.2.1")
    implementation("org.eclipse.milo:sdk-client:0.6.14")
    implementation("org.xerial:sqlite-jdbc:3.46.1.0")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

tasks.withType<Test>().configureEach { maxHeapSize = "256m" }

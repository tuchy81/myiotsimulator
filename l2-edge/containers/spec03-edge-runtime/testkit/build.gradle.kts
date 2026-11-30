plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

// 시험 키트 (스펙 03 §11.2): 사이트 스텁, 명령 시험 서명기, 저널 검사기, 번들 정책 검사, 가짜 PLC. 개발 환경 전용.
dependencies {
    implementation(project(":edge-common"))
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("org.xerial:sqlite-jdbc:3.46.1.0")
    implementation("com.ghgande:j2mod:3.2.1")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

tasks.withType<Test>().configureEach { maxHeapSize = "256m" }

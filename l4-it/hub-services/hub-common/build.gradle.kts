plugins {
    `java-library`
    id("io.spring.dependency-management")
}

the<io.spring.gradle.dependencymanagement.dsl.DependencyManagementExtension>().apply {
    imports { mavenBom("org.springframework.boot:spring-boot-dependencies:3.3.5") }
}

// 허브 서비스 공용 (Spring 웹·Kafka 클라이언트·Micrometer 는 api 로 내보낸다)
dependencies {
    api("com.myiot:iiot-contract:1.0.0")
    api("org.apache.kafka:kafka-clients")
    api("org.springframework.boot:spring-boot-starter-web")
    api("org.springframework.boot:spring-boot-starter-actuator")
    api("io.micrometer:micrometer-registry-prometheus")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

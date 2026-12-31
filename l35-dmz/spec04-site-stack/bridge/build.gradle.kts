plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

dependencies {
    implementation("com.myiot:iiot-contract:1.0.0")
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("org.apache.kafka:kafka-clients")
    implementation("com.hivemq:hivemq-mqtt-client:1.3.3")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

// 컨테이너 빌드는 -q로 돌므로 실패한 시험의 이름·원인을 quiet 수준에서도 찍는다
tasks.withType<Test>().configureEach {
    testLogging {
        quiet {
            events("failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }
}

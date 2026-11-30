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

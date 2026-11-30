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
    implementation("com.hivemq:hivemq-mqtt-client:1.3.3")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // 테스트에서 임시 인증서를 만들 때만 쓴다
    testImplementation("org.bouncycastle:bcpkix-jdk18on:1.78.1")
}

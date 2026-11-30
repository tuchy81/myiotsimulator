plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

dependencies {
    implementation("com.myiot:iiot-contract:1.0.0")
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("com.hivemq:hivemq-mqtt-client:1.3.3")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.78.1")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

dependencies {
    implementation(project(":contracts"))
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("com.hivemq:hivemq-mqtt-client:1.3.3")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

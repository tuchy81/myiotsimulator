plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

dependencies {
    implementation(project(":contracts"))
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml")
    implementation("com.hivemq:hivemq-mqtt-client:1.3.3")
    implementation("com.ghgande:j2mod:3.2.1")
    implementation("org.eclipse.milo:sdk-client:0.6.14")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

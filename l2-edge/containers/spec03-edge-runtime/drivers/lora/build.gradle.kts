// B05 공식 드라이버 팩 lora (LNS MQTT 구독형, 명령 없음). build/driver/driver.tar.gz
plugins { `java-library` }

version = "2.0.1"

base { archivesName.set("iiot-driver-lora") }

dependencies {
    compileOnly("com.myiot:iiot-collector-spi:1.0.0")
    implementation("com.hivemq:hivemq-mqtt-client:1.3.3")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.17.2")
    testImplementation("com.myiot:iiot-collector-spi:1.0.0")
    testImplementation(platform("org.junit:junit-bom:5.10.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach { maxHeapSize = "256m" }

apply(from = rootProject.file("driver-sdk/driver-pack.gradle.kts"))

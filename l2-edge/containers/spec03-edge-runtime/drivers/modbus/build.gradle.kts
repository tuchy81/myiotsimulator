// B05 공식 드라이버 팩 modbus (j2mod, 폴링형). build/driver/driver.tar.gz
plugins { `java-library` }

base { archivesName.set("iiot-driver-modbus") }

dependencies {
    compileOnly("com.myiot:iiot-collector-spi:1.0.0")
    implementation(project(":drivers:cmdarea"))
    // 시리얼(jSerialComm)은 네이티브 라이브러리를 품고 있어 뺀다 (driver.yaml native: false, Modbus TCP만)
    implementation("com.ghgande:j2mod:3.2.1") { exclude(group = "com.fazecast") }
    testImplementation("com.myiot:iiot-collector-spi:1.0.0")
    testImplementation(platform("org.junit:junit-bom:5.10.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach { maxHeapSize = "256m" }

apply(from = rootProject.file("driver-sdk/driver-pack.gradle.kts"))

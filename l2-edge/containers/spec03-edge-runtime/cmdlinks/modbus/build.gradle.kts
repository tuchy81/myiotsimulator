// B16-6 공식 명령 링크 팩 modbus 2.0.1. Modbus TCP (j2mod): holding register base + 오프셋. v2.2 C04 ModbusPlcLink·drivers/cmdarea를 옮김.
//   gradle :cmdlinks:modbus:cmdlinkPack   → build/cmdlink/cmdlink.tar.gz
//   gradle :cmdlinks:modbus:cmdlinkTck    → 적합성 시험 (핸드셰이크 5종은 cmdlink-tck 안의 modbus 가짜 PLC 하네스)
plugins { `java-library` }

base { archivesName.set("iiot-cmdlink-modbus") }

dependencies {
    compileOnly("com.myiot:iiot-cmdlink-spi:1.0.0")
    implementation("com.ghgande:j2mod:3.2.1")
    testImplementation("com.myiot:iiot-cmdlink-spi:1.0.0")
    testImplementation(project(":cmdlink-sdk:cmdlink-tck"))
    testImplementation(platform("org.junit:junit-bom:5.10.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach { maxHeapSize = "256m" }

extra["cmdlinkHarness"] = "modbus"
apply(from = rootProject.file("cmdlink-sdk/cmdlink-pack.gradle.kts"))

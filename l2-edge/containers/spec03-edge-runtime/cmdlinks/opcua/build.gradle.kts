// B16-6 공식 명령 링크 팩 opcua 2.0.1. OPC UA (Eclipse Milo): command.base 노드 아래 같은 이름의 노드. v2.2 C04 OpcUaPlcLink·drivers/cmdarea를 옮김.
//   gradle :cmdlinks:opcua:cmdlinkPack   → build/cmdlink/cmdlink.tar.gz
//   gradle :cmdlinks:opcua:cmdlinkTck    → 적합성 시험 (핸드셰이크 5종은 cmdlink-tck 안의 opcua 가짜 PLC 하네스)
plugins { `java-library` }

base { archivesName.set("iiot-cmdlink-opcua") }

dependencies {
    compileOnly("com.myiot:iiot-cmdlink-spi:1.0.0")
    implementation("org.eclipse.milo:sdk-client:0.6.14")
    testImplementation("com.myiot:iiot-cmdlink-spi:1.0.0")
    testImplementation(project(":cmdlink-sdk:cmdlink-tck"))
    testImplementation(platform("org.junit:junit-bom:5.10.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach { maxHeapSize = "256m" }

extra["cmdlinkHarness"] = "opcua"
apply(from = rootProject.file("cmdlink-sdk/cmdlink-pack.gradle.kts"))

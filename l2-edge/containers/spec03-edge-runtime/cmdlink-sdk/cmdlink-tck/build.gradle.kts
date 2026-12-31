// B16-4 명령 링크 적합성 시험 (cmdlink-tck). C04와 같은 격리 클래스 로더·같은 핸드셰이크(cmdlink-host)로 팩을 올려 검사한다.
//   java -cp … com.myiot.edge.linktck.CmdlinkTck --link-dir <풀린 팩> [--command src/tck/command.yaml] [--harness none|params|modbus|opcua]
//                                                [--report out.txt] [--cmd-ver 3.0.0]
// 링크 모듈은 cmdlink-pack.gradle.kts의 cmdlinkTck 작업으로 부른다 (단위 시험에 묶임).
// 가짜 PLC 하네스(modbus·opcua)는 시험 도구 쪽 의존성이다. 링크 팩은 격리 로더에 올라가므로 서로 섞이지 않는다.
plugins {
    `java-library`
    application
}

application { mainClass.set("com.myiot.edge.linktck.CmdlinkTck") }

dependencies {
    // 링크 팩 단위 시험도 FakePlc·하네스·계약 클래스를 쓴다
    api(project(":cmdlink-sdk:cmdlink-host"))
    implementation("com.ghgande:j2mod:3.2.1")
    implementation("org.eclipse.milo:sdk-server:0.6.14")
    testImplementation(platform("org.junit:junit-bom:5.10.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach { maxHeapSize = "256m" }

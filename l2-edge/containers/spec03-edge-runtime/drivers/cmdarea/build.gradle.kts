// B05 공식 드라이버(opcua, modbus)가 같이 쓰는 명령 영역 핸드셰이크 (스펙 00 §3.3). 의존성 없음 — 팩의 lib/에 같이 들어간다.
// C04 cmd-agent의 plc/Handshake와 같은 규칙이다 (계약 이관 후보 B06 CmdField).
plugins { `java-library` }

base { archivesName.set("iiot-driver-cmdarea") }

dependencies {
    compileOnly("com.myiot:iiot-collector-spi:1.0.0")
    testImplementation("com.myiot:iiot-collector-spi:1.0.0")
    testImplementation(platform("org.junit:junit-bom:5.10.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

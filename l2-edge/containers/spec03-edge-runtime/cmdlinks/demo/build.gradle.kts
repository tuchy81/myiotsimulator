// B16-4/B16-6 명령 링크 예제 팩 demo: 메모리 안 가짜 명령 영역 (장비 없음). 안내서와 cmdlink-tck 예제용. 새 링크는 이 모듈을 복사해서 시작한다.
//   gradle :cmdlinks:demo:cmdlinkPack   → build/cmdlink/cmdlink.tar.gz
//   gradle :cmdlinks:demo:cmdlinkTck    → 적합성 시험 (핸드셰이크 5종: 링크가 스스로 PLC를 흉내 내므로 하네스 params)
plugins { `java-library` }

base { archivesName.set("iiot-cmdlink-demo") }

dependencies {
    // SPI는 compileOnly: 실행 때는 C04가 준다 (팩에 넣지 않는다)
    compileOnly("com.myiot:iiot-cmdlink-spi:1.0.0")
    testImplementation("com.myiot:iiot-cmdlink-spi:1.0.0")
    testImplementation(project(":cmdlink-sdk:cmdlink-tck"))
    testImplementation(platform("org.junit:junit-bom:5.10.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach { maxHeapSize = "256m" }

extra["cmdlinkHarness"] = "params"
apply(from = rootProject.file("cmdlink-sdk/cmdlink-pack.gradle.kts"))

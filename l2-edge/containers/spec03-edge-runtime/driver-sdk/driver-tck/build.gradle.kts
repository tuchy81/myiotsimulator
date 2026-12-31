// B05 드라이버 적합성 시험 (driver-tck, 계약 2.0·수집 SPI 2: 스키마 필수·프로파일 v1·예시 장치 검사). 수집 호스트와 같은 격리 클래스 로더(edge-common DriverLoader)로 팩을 올려 검사한다.
//   java -cp … com.myiot.edge.tck.DriverTck --driver-dir <풀린 팩> [--device device.yaml] [--report out.txt] [--host-ver 3.0.0]
// 드라이버 모듈은 driver-pack.gradle.kts의 driverTck 작업으로 부른다 (단위 시험에 묶임).
plugins {
    java
    application
    id("io.spring.dependency-management")
}

dependencyManagement {
    imports { mavenBom(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES) }
}

application { mainClass.set("com.myiot.edge.tck.DriverTck") }

dependencies {
    implementation(project(":edge-common"))
    runtimeOnly("org.slf4j:slf4j-simple")
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach { maxHeapSize = "256m" }

// B05 수집 호스트 (이미지 iiot/collector-host). 프로토콜 코드 없음: 드라이버 팩 하나를 격리 클래스 로더로 올려 돌린다.
plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

dependencies {
    implementation(project(":edge-common"))
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.micrometer:micrometer-registry-prometheus")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

tasks.withType<Test>().configureEach { maxHeapSize = "256m" }

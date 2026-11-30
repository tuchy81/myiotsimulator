plugins {
    java
    id("org.springframework.boot")
}

// 시험 키트: raw 생성기, 명령 시험 발행기, 카탈로그 검사기 (스펙 05 §7). Spring 은 쓰지 않고 실행 jar 포장에만 플러그인을 쓴다.
dependencies {
    implementation(project(":catalog-core"))
    implementation("com.myiot:iiot-contract:1.0.0")
    implementation("org.slf4j:slf4j-simple:2.0.13")

    testImplementation(platform("org.junit:junit-bom:5.10.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

springBoot {
    mainClass.set("com.myiot.kafkatestkit.Main")
}

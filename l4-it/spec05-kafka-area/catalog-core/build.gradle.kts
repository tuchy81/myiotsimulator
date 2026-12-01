plugins {
    `java-library`
}

dependencies {
    api("com.myiot:iiot-contract:1.0.0")
    api("org.apache.kafka:kafka-clients:3.7.1")

    testImplementation(platform("org.junit:junit-bom:5.10.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testRuntimeOnly("org.slf4j:slf4j-simple:2.0.13")
}

// 카탈로그 파일을 클래스패스에도 넣는다 (디렉터리를 마운트하지 않았을 때의 기본값, 단위 테스트)
tasks.processResources {
    from("../catalog") { into("catalog"); exclude("sites.yaml") }
}

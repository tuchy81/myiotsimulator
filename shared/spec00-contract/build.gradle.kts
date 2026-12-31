// 스펙 00 공통 계약 라이브러리 빌드. 다른 파트는 includeBuild로 끌어다 쓴다 (com.myiot:iiot-contract).
plugins {
    id("com.google.protobuf") version "0.9.4" apply false
}
allprojects {
    group = "com.myiot"
    version = "1.0.0"
    repositories { mavenCentral() }
}
subprojects {
    apply(plugin = "java-library")
    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.release.set(21)
        options.compilerArgs.add("-parameters")
    }
    tasks.withType<Test>().configureEach { useJUnitPlatform() }
    // 재현 가능한 jar (같은 소스 → 같은 바이트)
    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
}

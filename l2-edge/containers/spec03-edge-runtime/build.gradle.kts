plugins {
    id("org.springframework.boot") version "3.3.5" apply false
    id("io.spring.dependency-management") version "1.1.6" apply false
}

allprojects {
    group = "com.myiot"
    version = "1.0.0"
    repositories { mavenCentral() }
}

subprojects {
    // 중간 디렉터리(예: console, testkit)는 빌드 대상이 아니다
    if (subprojects.isNotEmpty()) return@subprojects
    apply(plugin = "java")
    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.release.set(21)
        options.compilerArgs.add("-parameters")
    }
    tasks.withType<Test>().configureEach { useJUnitPlatform() }
    // 재현 가능한 산출물: 같은 소스면 jar·팩(tar.gz)의 바이트가 같아야 한다.
    // 팩의 버전 태그는 불변이라, 빌드할 때마다 다이제스트가 달라지면 CI 재실행이 "tag already points to …"로 멈춘다.
    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
}

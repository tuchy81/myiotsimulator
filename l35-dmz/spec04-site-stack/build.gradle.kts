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
}

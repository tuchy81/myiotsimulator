plugins {
    id("org.springframework.boot") version "3.3.5" apply false
    id("io.spring.dependency-management") version "1.1.6" apply false
}

allprojects {
    group = "com.myiot"
    // P4 모듈 버전 (구현 사양서 §1.6). 계약 2.0 전환과 함께 2.0.0. 계약 라이브러리의 Maven 좌표(com.myiot:iiot-contract:1.0.0)와는 별개다.
    // 콘솔 D1·D2의 구성요소 버전은 이 값을 빌드 정보(META-INF/build-info.properties)로 읽는다 (점검 B-18).
    version = "2.0.0"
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
    // Spring Boot 모듈: 빌드 정보를 jar에 넣는다 → BuildProperties 빈, /actuator/info 의 build.version.
    // 빌드 시각은 뺀다 (넣으면 빌드할 때마다 jar가 달라져 캐시가 깨진다)
    plugins.withId("org.springframework.boot") {
        extensions.configure<org.springframework.boot.gradle.dsl.SpringBootExtension> {
            buildInfo { excludes.set(setOf("time")) }
        }
    }
}

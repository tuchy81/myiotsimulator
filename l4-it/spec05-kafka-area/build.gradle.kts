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
    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        // -q 로 돌려도 결과 한 줄은 보이게 한다
        addTestListener(object : TestListener {
            override fun beforeSuite(suite: TestDescriptor) {}
            override fun beforeTest(testDescriptor: TestDescriptor) {}
            override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {
                // 실패한 테스트는 -q 로 돌려도 이름과 이유가 보이게 한다
                if (result.resultType == TestResult.ResultType.FAILURE) {
                    println("FAILED ${testDescriptor.className}.${testDescriptor.name}: ${result.exception}")
                }
            }
            override fun afterSuite(suite: TestDescriptor, result: TestResult) {
                if (suite.parent == null) {
                    println("TEST ${project.path}: ${result.testCount} tests, ${result.failedTestCount} failed, " +
                            "${result.skippedTestCount} skipped -> ${result.resultType}")
                }
            }
        })
    }
}

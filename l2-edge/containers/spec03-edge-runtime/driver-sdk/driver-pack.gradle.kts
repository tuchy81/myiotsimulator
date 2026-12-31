// B05 드라이버 팩 포장 (INTERFACES §1.1). 드라이버 모듈의 build.gradle.kts에서
//   apply(from = rootProject.file("driver-sdk/driver-pack.gradle.kts"))
// 로 쓴다. 입력:
//   src/driver/driver.yaml                    (필수) 팩 선언 (DriverManifest)
//   src/driver/schema/connector.schema.json   (필수, D-4) 장치 설정 스키마 (커넥터 스키마 프로파일 v1)
//   src/tck/device.yaml                       (필수) driver-tck가 스키마 검사·행동 시험에 쓸 예시 장치 (계약 2.0 devices[] 원소)
// 결과:
//   build/driver/pack/        풀린 팩 (driver.yaml, lib/*.jar, schema/, sbom.cdx.json)  ← 개발 모드에서 그대로 마운트
//   build/driver/driver.tar.gz
//   build/driver/tck-report.txt (driverTck)
// 드라이버 jar와 runtimeClasspath의 의존 jar가 lib/에 들어간다. SPI(iiot-collector-spi)는 compileOnly로 두고 넣지 않는다 (호스트가 준다).

val packDir = layout.buildDirectory.dir("driver/pack")
val driverRuntime = configurations.getByName("runtimeClasspath")

val driverStage = tasks.register<Sync>("driverStage") {
    group = "driver"
    description = "드라이버 팩 디렉터리를 만든다 (build/driver/pack)"
    dependsOn("jar")
    doFirst {
        if (!file("src/driver/schema/connector.schema.json").isFile)
            throw GradleException("src/driver/schema/connector.schema.json is required (B16-2, D-4)")
    }
    into(packDir)
    from("src/driver") {
        include("driver.yaml")
        include("schema/**")
    }
    into("lib") {
        from(tasks.named("jar"))
        from(driverRuntime) { exclude("iiot-collector-spi-*.jar") }
    }
    doLast {
        // 간단한 SBOM (CycloneDX 1.5 JSON): 드라이버 jar와 의존 jar의 이름·버전·SHA-256
        val out = packDir.get().asFile
        fun sha256(f: File): String {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            f.inputStream().use { s ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
        fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
        val byFile = driverRuntime.resolvedConfiguration.resolvedArtifacts.associateBy { it.file.name }
        val comps = File(out, "lib").listFiles()!!.filter { it.name.endsWith(".jar") }.sortedBy { it.name }.map { f ->
            val a = byFile[f.name]
            val group = a?.moduleVersion?.id?.group ?: project.group.toString()
            val name = a?.moduleVersion?.id?.name ?: f.name.removeSuffix(".jar")
            val ver = a?.moduleVersion?.id?.version ?: project.version.toString()
            """    {"type":"library","group":"${esc(group)}","name":"${esc(name)}","version":"${esc(ver)}",""" +
                """"purl":"pkg:maven/${esc(group)}/${esc(name)}@${esc(ver)}","hashes":[{"alg":"SHA-256","content":"${sha256(f)}"}],""" +
                """"properties":[{"name":"iiot:file","value":"lib/${esc(f.name)}"}]}"""
        }
        val manifest = File(out, "driver.yaml").readText()
        val dname = Regex("(?m)^name:\\s*(\\S+)").find(manifest)?.groupValues?.get(1) ?: project.name
        val dver = Regex("(?m)^version:\\s*(\\S+)").find(manifest)?.groupValues?.get(1) ?: project.version.toString()
        File(out, "sbom.cdx.json").writeText(
            "{\n  \"bomFormat\":\"CycloneDX\",\"specVersion\":\"1.5\",\"version\":1,\n" +
                "  \"metadata\":{\"component\":{\"type\":\"application\",\"name\":\"iiot-edge-driver-$dname\",\"version\":\"$dver\"}},\n" +
                "  \"components\":[\n" + comps.joinToString(",\n") + "\n  ]\n}\n")
    }
}

tasks.register<Tar>("driverPack") {
    group = "driver"
    description = "driver.tar.gz를 만든다 (build/driver/driver.tar.gz)"
    dependsOn(driverStage)
    from(packDir)
    compression = Compression.GZIP
    archiveFileName.set("driver.tar.gz")
    destinationDirectory.set(layout.buildDirectory.dir("driver"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

// 적합성 시험 (driver-tck): 풀린 팩을 수집 호스트와 같은 격리 클래스 로더로 올려 검사한다. 단위 시험(test)에 묶는다.
val driverTckClasspath = configurations.create("driverTckClasspath")
dependencies {
    // edge-common·driver-tck의 버전 없는 의존성(slf4j 등)을 이 구성에서도 풀 수 있게 Spring Boot BOM을 platform으로 건다
    add("driverTckClasspath", platform("org.springframework.boot:spring-boot-dependencies:3.3.5"))
    add("driverTckClasspath", project(":driver-sdk:driver-tck"))
}

val driverTck = tasks.register<JavaExec>("driverTck") {
    group = "driver"
    description = "driver-tck로 팩을 검사한다"
    dependsOn(driverStage)
    classpath = driverTckClasspath
    mainClass.set("com.myiot.edge.tck.DriverTck")
    maxHeapSize = "256m"
    val report = layout.buildDirectory.file("driver/tck-report.txt")
    val device = file("src/tck/device.yaml")
    doFirst {
        args("--driver-dir", packDir.get().asFile.absolutePath, "--report", report.get().asFile.absolutePath)
        if (device.exists()) args("--device", device.absolutePath)
    }
}

tasks.named("test") { dependsOn(driverTck) }

// B16-4 명령 링크 팩 포장 (INTERFACES-v2.3 §3). 명령 링크 모듈의 build.gradle.kts에서
//   extra["cmdlinkHarness"] = "modbus"          // 선택: cmdlink-tck 핸드셰이크 5종 하네스 (none|params|modbus|opcua, 기본 none)
//   apply(from = rootProject.file("cmdlink-sdk/cmdlink-pack.gradle.kts"))
// 로 쓴다. 입력:
//   src/cmdlink/cmdlink.yaml                    (필수) 팩 선언 (CommandLinkManifest, kind EdgeCommandLink)
//   src/cmdlink/schema/connector.schema.json    (필수, D-4) 장치 command {endpoint, base, params} 스키마 (프로파일 v1)
//   src/tck/command.yaml                        (필수) cmdlink-tck가 쓸 예시 장치 (devices[] 원소, command 포함)
// 결과:
//   build/cmdlink/pack/            풀린 팩 (cmdlink.yaml, lib/*.jar, schema/, sbom.cdx.json)  ← 개발 모드에서 그대로 마운트
//   build/cmdlink/cmdlink.tar.gz
//   build/cmdlink/tck-report.txt   (cmdlinkTck)
// 링크 jar와 runtimeClasspath의 의존 jar가 lib/에 들어간다. SPI(iiot-cmdlink-spi)는 compileOnly로 두고 넣지 않는다 (C04가 준다).

val cmdlinkPackDir = layout.buildDirectory.dir("cmdlink/pack")
val cmdlinkRuntime = configurations.getByName("runtimeClasspath")

val cmdlinkStage = tasks.register<Sync>("cmdlinkStage") {
    group = "cmdlink"
    description = "명령 링크 팩 디렉터리를 만든다 (build/cmdlink/pack)"
    dependsOn("jar")
    into(cmdlinkPackDir)
    from("src/cmdlink") {
        include("cmdlink.yaml")
        include("schema/**")
    }
    into("lib") {
        from(tasks.named("jar"))
        from(cmdlinkRuntime) { exclude("iiot-cmdlink-spi-*.jar") }
    }
    doFirst {
        if (!file("src/cmdlink/cmdlink.yaml").isFile) throw GradleException("src/cmdlink/cmdlink.yaml missing")
        if (!file("src/cmdlink/schema/connector.schema.json").isFile)
            throw GradleException("src/cmdlink/schema/connector.schema.json missing (D-4: every command link pack must ship a schema)")
    }
    doLast {
        // 간단한 SBOM (CycloneDX 1.5 JSON): 링크 jar와 의존 jar의 이름·버전·SHA-256
        val out = cmdlinkPackDir.get().asFile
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
        val byFile = cmdlinkRuntime.resolvedConfiguration.resolvedArtifacts.associateBy { it.file.name }
        val comps = File(out, "lib").listFiles()!!.filter { it.name.endsWith(".jar") }.sortedBy { it.name }.map { f ->
            val a = byFile[f.name]
            val group = a?.moduleVersion?.id?.group ?: project.group.toString()
            val name = a?.moduleVersion?.id?.name ?: f.name.removeSuffix(".jar")
            val ver = a?.moduleVersion?.id?.version ?: project.version.toString()
            """    {"type":"library","group":"${esc(group)}","name":"${esc(name)}","version":"${esc(ver)}",""" +
                """"purl":"pkg:maven/${esc(group)}/${esc(name)}@${esc(ver)}","hashes":[{"alg":"SHA-256","content":"${sha256(f)}"}],""" +
                """"properties":[{"name":"iiot:file","value":"lib/${esc(f.name)}"}]}"""
        }
        val manifest = File(out, "cmdlink.yaml").readText()
        val lname = Regex("(?m)^name:\\s*(\\S+)").find(manifest)?.groupValues?.get(1) ?: project.name
        val lver = Regex("(?m)^version:\\s*(\\S+)").find(manifest)?.groupValues?.get(1) ?: project.version.toString()
        File(out, "sbom.cdx.json").writeText(
            "{\n  \"bomFormat\":\"CycloneDX\",\"specVersion\":\"1.5\",\"version\":1,\n" +
                "  \"metadata\":{\"component\":{\"type\":\"application\",\"name\":\"iiot-edge-cmdlink-$lname\",\"version\":\"$lver\"}},\n" +
                "  \"components\":[\n" + comps.joinToString(",\n") + "\n  ]\n}\n")
    }
}

tasks.register<Tar>("cmdlinkPack") {
    group = "cmdlink"
    description = "cmdlink.tar.gz를 만든다 (build/cmdlink/cmdlink.tar.gz)"
    dependsOn(cmdlinkStage)
    from(cmdlinkPackDir)
    compression = Compression.GZIP
    archiveFileName.set("cmdlink.tar.gz")
    destinationDirectory.set(layout.buildDirectory.dir("cmdlink"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

// 적합성 시험 (cmdlink-tck): 풀린 팩을 C04와 같은 격리 클래스 로더로 올려 검사하고, 하네스가 있으면 핸드셰이크 5종을 돌린다. 단위 시험(test)에 묶는다.
val cmdlinkTckClasspath = configurations.create("cmdlinkTckClasspath")
dependencies {
    add("cmdlinkTckClasspath", project(":cmdlink-sdk:cmdlink-tck"))
    add("cmdlinkTckClasspath", "org.slf4j:slf4j-simple:2.0.13") // 시험 도구 로그 (Milo 서버·j2mod)
}

val cmdlinkTck = tasks.register<JavaExec>("cmdlinkTck") {
    group = "cmdlink"
    description = "cmdlink-tck로 팩을 검사한다 (build/cmdlink/tck-report.txt)"
    dependsOn(cmdlinkStage)
    classpath = cmdlinkTckClasspath
    mainClass.set("com.myiot.edge.linktck.CmdlinkTck")
    maxHeapSize = "256m"
    val report = layout.buildDirectory.file("cmdlink/tck-report.txt")
    val command = file("src/tck/command.yaml")
    val harness = (project.findProperty("cmdlinkHarness") ?: "none").toString()
    inputs.dir(cmdlinkPackDir)
    inputs.file(command).optional()
    outputs.file(report)
    doFirst {
        args("--link-dir", cmdlinkPackDir.get().asFile.absolutePath, "--report", report.get().asFile.absolutePath, "--harness", harness)
        if (command.exists()) args("--command", command.absolutePath)
    }
}

tasks.named("test") { dependsOn(cmdlinkTck) }

package com.myiot.edge.collector.host;

import com.myiot.contracts.Json;
import com.myiot.edge.spi.CollectorDriverFactory;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/** 시험용 드라이버 팩을 그 자리에서 컴파일해 만든다 (driver.yaml + lib/fake.jar). */
final class DriverPacks {
    private DriverPacks() {}

    static String cp(Class<?> c) throws Exception {
        return Path.of(c.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    /** sources: 경로("fake/FakeFactory.java") → 소스. services: 팩토리 클래스 이름 목록. */
    static Path build(Path root, String name, Map<String, String> sources, List<String> services) throws Exception {
        Path src = Files.createDirectories(root.resolve("src"));
        Path classes = Files.createDirectories(root.resolve("classes"));
        List<String> files = new ArrayList<>();
        for (Map.Entry<String, String> e : sources.entrySet()) {
            Path f = src.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
            files.add(f.toString());
        }
        JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
        List<String> args = new ArrayList<>(List.of("-d", classes.toString(), "-cp",
                cp(CollectorDriverFactory.class) + java.io.File.pathSeparator + cp(Json.class), "--release", "21"));
        args.addAll(files);
        int rc = jc.run(null, null, null, args.toArray(String[]::new));
        if (rc != 0) throw new IllegalStateException("compile failed");
        Path pack = Files.createDirectories(root.resolve("pack"));
        Path lib = Files.createDirectories(pack.resolve("lib"));
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(lib.resolve(name + "-driver.jar")));
             Stream<Path> walk = Files.walk(classes)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                jar.putNextEntry(new JarEntry(classes.relativize(p).toString().replace('\\', '/')));
                jar.write(Files.readAllBytes(p));
                jar.closeEntry();
            }
            jar.putNextEntry(new JarEntry("META-INF/services/com.myiot.edge.spi.CollectorDriverFactory"));
            jar.write(String.join("\n", services).getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }
        try (OutputStream o = Files.newOutputStream(pack.resolve("driver.yaml"))) {
            o.write(("""
                    apiVersion: iiot/v1
                    kind: EdgeDriver
                    name: %s
                    version: 1.0.0
                    spiVersion: "1"
                    minHostVer: 2.0.0
                    maker: test
                    mode: poll
                    capabilities: [read]
                    resources: { cpus: "0.5", memory: 512m }
                    native: false
                    review: { id: T-1, level: read }
                    """.formatted(name)).getBytes(StandardCharsets.UTF_8));
        }
        return pack;
    }
}

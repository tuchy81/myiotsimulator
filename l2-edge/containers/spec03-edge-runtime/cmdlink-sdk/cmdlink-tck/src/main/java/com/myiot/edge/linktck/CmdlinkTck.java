package com.myiot.edge.linktck;

import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.Json;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.cmdlink.CommandLinkManifest;
import com.myiot.contracts.cmdlink.CommandLinkManifestValidator;
import com.myiot.contracts.connector.ConnectorSchema;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.edge.cmdlink.CommandField;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.LinkContext;
import com.myiot.edge.cmdlink.LinkException;
import com.myiot.edge.cmdlink.LinkLogger;
import com.myiot.edge.linkhost.CommandLinkLoader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.jar.JarFile;
import java.util.stream.Collectors;

/**
 * 명령 링크 적합성 시험 (B16-4 검수, INTERFACES-v2.3 §7). 풀린 명령 링크 팩을 C04와 같은 격리 클래스 로더(cmdlink-host)로 올려 본다.
 * <pre>
 * L1 cmdlink.yaml 검사 (CommandLinkManifestValidator: kind EdgeCommandLink, spiVersion "1", review.reviewers ≥ 2, minCmdVer는 --cmd-ver 기준)
 * L2 lib/*.jar, SPI 미포함, 서비스 등록, SBOM
 * L3 schema/connector.schema.json 있음 + 프로파일 v1 + src/tck/command.yaml({endpoint, base, params, deviceParams})이 스키마 통과
 * L4 금지 API 바이트코드 검사 (링크 자신의 jar는 실패, 의존 jar는 경고)
 * L5 ServiceLoader로 팩토리 1개, name = cmdlink.yaml name, spiVersion = "1", 격리(호스트 라이브러리가 안 보임)
 * L6 create(ctx), health(), connect(): 성공하거나 LinkException으로 30초 안에 끝남, 읽기 필드에 쓰기 거부
 * L7 시뮬레이터 핸드셰이크 5종 (수락·거부·무응답·재읽기 불일치·SEQ 재전송) — --harness가 none이면 경고
 * L8 close() 두 번
 * </pre>
 * 하나라도 FAIL이면 종료 코드 1.
 */
public final class CmdlinkTck {
    public static final String DEFAULT_CMD_VER = "3.0.0";
    static final long CONNECT_TIMEOUT_S = 30;

    public enum Level { PASS, WARN, FAIL }

    public record Line(Level level, String id, String text) {
        @Override
        public String toString() {
            return String.format("%-4s  %-3s %s", level, id, text);
        }
    }

    private final List<Line> lines = new ArrayList<>();

    void pass(String id, String t) { lines.add(new Line(Level.PASS, id, t)); }

    void warn(String id, String t) { lines.add(new Line(Level.WARN, id, t)); }

    void fail(String id, String t) { lines.add(new Line(Level.FAIL, id, t)); }

    public List<Line> lines() { return lines; }

    public boolean failed() { return lines.stream().anyMatch(l -> l.level() == Level.FAIL); }

    /** 시험 전체. command: 예시 장치(src/tck/command.yaml, 필수). harness: none|params|modbus|opcua. */
    public CmdlinkTck run(Path dir, Path command, String harness, String cmdVer) {
        // L1
        CommandLinkManifest m;
        try {
            m = CommandLinkManifestValidator.parse(Files.readString(dir.resolve(BundleSpec.CMDLINK_FILE)));
        } catch (Exception e) {
            fail("L1", BundleSpec.CMDLINK_FILE + " unreadable: " + e.getMessage());
            return this;
        }
        List<String> errs = CommandLinkManifestValidator.validate(m, null, cmdVer);
        if (errs.isEmpty()) pass("L1", "cmdlink.yaml valid: " + m.name() + "@" + m.version() + " minCmdVer=" + m.minCmdVer()
                + " review=" + (m.review() == null ? null : m.review().id() + "/" + m.review().reviewers()));
        else errs.forEach(e -> fail("L1", "cmdlink.yaml: " + e));
        if (m.name() == null) return this;

        // L2
        List<Path> jars;
        try {
            jars = CommandLinkLoader.jars(dir);
        } catch (IOException e) {
            fail("L2", e.getMessage());
            return this;
        }
        List<Path> own = new ArrayList<>();
        for (Path j : jars) {
            try (JarFile jf = new JarFile(j.toFile())) {
                if (jf.getEntry("com/myiot/edge/cmdlink/CommandLinkFactory.class") != null)
                    fail("L2", j.getFileName() + " contains command link SPI classes (SPI is provided by C04)");
                if (jf.getEntry("META-INF/services/com.myiot.edge.cmdlink.CommandLinkFactory") != null) own.add(j);
            } catch (IOException e) {
                fail("L2", "unreadable jar " + j.getFileName() + ": " + e.getMessage());
            }
        }
        pass("L2", jars.size() + " jar(s) in lib/, link jar(s): " + own.stream().map(p -> p.getFileName().toString()).toList());
        if (!Files.exists(dir.resolve("sbom.cdx.json"))) warn("L2", "sbom.cdx.json missing (required for review)");
        if (own.isEmpty()) fail("L2", "no jar registers META-INF/services/com.myiot.edge.cmdlink.CommandLinkFactory");

        // L3
        EdgeConfig.Device dev = schema(dir, command, m.name());

        // L4 (적재 전에: 정적 검사)
        scan(jars, own);

        // L5
        CommandLinkLoader.Loaded loaded;
        try {
            loaded = CommandLinkLoader.load(dir, m.name(), null);
        } catch (Exception e) {
            fail("L5", "factory: " + e.getMessage());
            return this;
        }
        try (loaded) {
            pass("L5", "factory " + loaded.factory().getClass().getName() + " name=" + loaded.factory().name()
                    + " spiVersion=" + loaded.factory().spiVersion());
            boolean leak = false;
            for (String hostClass : List.of("com.myiot.contracts.Json", "com.fasterxml.jackson.databind.ObjectMapper",
                    "com.myiot.edge.linkhost.CommandLinkLoader", "com.myiot.edge.linktck.CmdlinkTck")) {
                try {
                    Class<?> c = Class.forName(hostClass, false, loaded.loader());
                    if (c.getClassLoader() != loaded.loader()) {
                        fail("L5", "host class visible to command link: " + hostClass);
                        leak = true;
                    }
                } catch (ClassNotFoundException | LinkageError expected) {
                    // 보이지 않아야 한다
                }
            }
            if (!leak) pass("L5", "isolated: host libraries are not visible, SPI comes from C04");
            if (dev != null) {
                behaviour(loaded, dev);
                handshakes(loaded, dev, harness);
            }
        }
        return this;
    }

    private EdgeConfig.Device schema(Path dir, Path command, String name) {
        Path sf = dir.resolve(BundleSpec.CONNECTOR_SCHEMA_FILE);
        if (!Files.isRegularFile(sf)) {
            fail("L3", BundleSpec.CONNECTOR_SCHEMA_FILE + " missing (D-4: every pack must ship it)");
            return null;
        }
        ConnectorSchema schema;
        try {
            schema = ConnectorSchema.parse(Files.readString(sf));
            pass("L3", BundleSpec.CONNECTOR_SCHEMA_FILE + " is within connector schema profile v1");
        } catch (Exception e) {
            fail("L3", e.getMessage());
            return null;
        }
        if (command == null || !Files.isRegularFile(command)) {
            fail("L3", "src/tck/command.yaml missing (example device with command, validated against the schema)");
            return null;
        }
        EdgeConfig.Device dev;
        try {
            dev = Yaml.read(Files.readString(command), EdgeConfig.Device.class);
        } catch (Exception e) {
            fail("L3", "command.yaml unreadable: " + e.getMessage());
            return null;
        }
        if (dev.command() == null || dev.command().whitelist() == null || dev.command().whitelist().isEmpty()) {
            fail("L3", "command.yaml: device needs command with at least one whitelist entry");
            return null;
        }
        if (!name.equals(dev.command().link())) fail("L3", "command.yaml: command.link " + dev.command().link() + " != " + name);
        Map<String, Object> obj = linkObject(dev);
        List<String> e = schema.validate(Json.MAPPER.valueToTree(obj), "devices[" + dev.deviceId() + "].command");
        if (e.isEmpty()) pass("L3", "command.yaml passes the schema: " + obj);
        else e.forEach(x -> fail("L3", x));
        return dev;
    }

    /** 명령 링크 스키마의 검사 대상 {endpoint, base, params, deviceParams} (계약 EdgeConfigValidator와 같다). */
    static Map<String, Object> linkObject(EdgeConfig.Device d) {
        Map<String, Object> o = new LinkedHashMap<>();
        if (d.endpoint() != null) o.put("endpoint", d.endpoint());
        if (d.command().base() != null) o.put("base", d.command().base());
        if (d.command().params() != null) o.put("params", d.command().params());
        if (d.params() != null) o.put("deviceParams", d.params());
        return o;
    }

    private void scan(List<Path> jars, List<Path> own) {
        int depFindings = 0;
        List<String> depSamples = new ArrayList<>();
        boolean ownClean = true;
        for (Path j : jars) {
            List<BytecodeScanner.Finding> f;
            try {
                f = BytecodeScanner.scanJar(j);
            } catch (IOException e) {
                fail("L4", "cannot scan " + j.getFileName() + ": " + e.getMessage());
                continue;
            }
            if (own.contains(j)) {
                for (BytecodeScanner.Finding x : f) {
                    fail("L4", "forbidden API in " + j.getFileName() + ": " + x);
                    ownClean = false;
                }
            } else if (!f.isEmpty()) {
                depFindings += f.size();
                Set<String> rules = f.stream().map(BytecodeScanner.Finding::rule).collect(Collectors.toCollection(java.util.TreeSet::new));
                depSamples.add(j.getFileName() + " " + rules);
            }
        }
        if (ownClean) pass("L4", "no forbidden API in command link jar(s)");
        if (depFindings > 0) warn("L4", depFindings + " forbidden-API reference(s) in dependency jars (review with SBOM): " + depSamples);
    }

    /** 장치 설정 → LinkContext (C04 CmdRuntime과 같은 매핑). */
    public static LinkContext context(EdgeConfig.Device dev, String endpoint, String base, Map<String, Object> params, Path work) {
        List<LinkContext.Tag> tags = new ArrayList<>();
        if (dev.tags() != null) for (EdgeConfig.Tag t : dev.tags())
            tags.add(new LinkContext.Tag(t.tag(), t.type(), t.addr(), t.params() == null ? Map.of() : t.params()));
        LinkLogger log = new LinkLogger() {
            @Override
            public void info(String msg) { }

            @Override
            public void warn(String msg, Throwable t) { }

            @Override
            public void debug(String msg) { }
        };
        Map<String, Object> p = params == null ? Map.of() : Map.copyOf(params);
        Map<String, Object> dp = dev.params() == null ? Map.of() : Map.copyOf(dev.params());
        List<LinkContext.Tag> tl = List.copyOf(tags);
        return new LinkContext() {
            @Override
            public String deviceId() { return dev.deviceId(); }

            @Override
            public String endpoint() { return endpoint; }

            @Override
            public String commandBase() { return base; }

            @Override
            public Map<String, Object> params() { return p; }

            @Override
            public Map<String, Object> deviceParams() { return dp; }

            @Override
            public List<Tag> tags() { return tl; }

            @Override
            public Path workDir() { return work; }

            @Override
            public LinkLogger log() { return log; }
        };
    }

    private void behaviour(CommandLinkLoader.Loaded loaded, EdgeConfig.Device dev) {
        Path work;
        try {
            work = Files.createTempDirectory("cmdlink-tck-work");
        } catch (IOException e) {
            fail("L6", e.toString());
            return;
        }
        ExecutorService ex = executor(loaded.loader());
        CommandLink link = null;
        try {
            try {
                link = loaded.factory().create(context(dev, dev.endpoint(), dev.command().base(), dev.command().params(), work));
            } catch (Throwable t) {
                fail("L6", "create() threw " + t);
                return;
            }
            if (link == null) {
                fail("L6", "create() returned null");
                return;
            }
            if (link.health() == null) fail("L6", "health() returned null");
            CommandLink l = link;
            Throwable err = call(ex, () -> {
                l.connect();
                return null;
            }, CONNECT_TIMEOUT_S);
            if (err == null) pass("L6", "connect() to " + dev.endpoint() + " succeeded");
            else if (err instanceof LinkException le) pass("L6", "connect() failed with LinkException(reason=" + le.reason() + ") as required");
            else if (err instanceof TimeoutException) fail("L6", "connect() did not return within " + CONNECT_TIMEOUT_S + "s");
            else fail("L6", "connect() must fail with LinkException, threw " + err);
            Throwable w = call(ex, () -> {
                l.write(CommandField.CMD_ACK, Boolean.TRUE);
                return null;
            }, 15);
            if (w instanceof LinkException) pass("L6", "write() of a PLC-owned field (CMD_ACK) is refused with LinkException");
            else fail("L6", "write(CMD_ACK) must throw LinkException (link writes only HB_EDGE, CMD_SEQ, CMD_CODE, CMD_VALUE, CMD_REQ), got " + w);
        } finally {
            if (link != null) {
                CommandLink l = link;
                Throwable c1 = call(ex, () -> {
                    l.close();
                    return null;
                }, 15);
                Throwable c2 = call(ex, () -> {
                    l.close();
                    return null;
                }, 15);
                if (c1 != null || c2 != null) fail("L8", "close() threw " + (c1 != null ? c1 : c2));
                else pass("L8", "close() twice without error");
            }
            ex.shutdownNow();
        }
    }

    private void handshakes(CommandLinkLoader.Loaded loaded, EdgeConfig.Device dev, String harness) {
        if (harness == null || "none".equals(harness)) {
            warn("L7", "handshake scenarios skipped (--harness none): run them against the simulator before review");
            return;
        }
        Path work;
        try {
            work = Files.createTempDirectory("cmdlink-tck-hs");
        } catch (IOException e) {
            fail("L7", e.toString());
            return;
        }
        ClassLoader prev = Thread.currentThread().getContextClassLoader();
        try (Harness h = Harness.of(harness)) {
            Thread.currentThread().setContextClassLoader(loaded.loader());
            List<HandshakeScenarios.Outcome> out = HandshakeScenarios.run(h, dev,
                    s -> loaded.factory().create(context(dev, s.endpoint(), s.base(), s.params(), work)));
            for (HandshakeScenarios.Outcome o : out) {
                if (o.pass()) pass("L7", o.scenario() + " [" + harness + "]: " + o.detail());
                else fail("L7", o.scenario() + " [" + harness + "]: " + o.detail());
            }
        } catch (Exception e) {
            fail("L7", "harness " + harness + ": " + e);
        } finally {
            Thread.currentThread().setContextClassLoader(prev);
        }
    }

    private static ExecutorService executor(ClassLoader cl) {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "tck-call");
            t.setDaemon(true);
            t.setContextClassLoader(cl);
            return t;
        });
    }

    private static Throwable call(ExecutorService ex, Callable<Void> c, long timeoutS) {
        Future<Void> f = ex.submit(c);
        try {
            f.get(timeoutS, TimeUnit.SECONDS);
            return null;
        } catch (TimeoutException e) {
            f.cancel(true);
            return e;
        } catch (java.util.concurrent.ExecutionException e) {
            return e.getCause();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return e;
        }
    }

    public String report(Path dir) {
        StringBuilder sb = new StringBuilder("cmdlink-tck " + dir + "\n");
        lines.forEach(l -> sb.append(l).append('\n'));
        long f = lines.stream().filter(l -> l.level() == Level.FAIL).count();
        long w = lines.stream().filter(l -> l.level() == Level.WARN).count();
        sb.append(f == 0 ? "TCK RESULT: PASS" : "TCK RESULT: FAIL").append(" (fail ").append(f).append(", warn ").append(w).append(")\n");
        return sb.toString();
    }

    public static void main(String[] a) throws Exception {
        Path dir = null;
        Path command = null;
        Path report = null;
        String harness = "none";
        String cmdVer = DEFAULT_CMD_VER;
        for (int i = 0; i < a.length; i++) {
            switch (a[i]) {
                case "--link-dir" -> dir = Path.of(a[++i]);
                case "--command" -> command = Path.of(a[++i]);
                case "--report" -> report = Path.of(a[++i]);
                case "--harness" -> harness = a[++i];
                case "--cmd-ver" -> cmdVer = a[++i];
                default -> {
                    System.err.println("usage: cmdlink-tck --link-dir <unpacked pack> --command command.yaml [--harness none|params|modbus|opcua]"
                            + " [--report file] [--cmd-ver 3.0.0]");
                    System.exit(2);
                }
            }
        }
        if (dir == null) {
            System.err.println("--link-dir required");
            System.exit(2);
        }
        CmdlinkTck t = new CmdlinkTck().run(dir, command, harness, cmdVer);
        String out = t.report(dir);
        System.out.print(out);
        if (report != null) {
            Files.createDirectories(report.toAbsolutePath().getParent());
            Files.writeString(report, out);
        }
        System.exit(t.failed() ? 1 : 0);
    }
}

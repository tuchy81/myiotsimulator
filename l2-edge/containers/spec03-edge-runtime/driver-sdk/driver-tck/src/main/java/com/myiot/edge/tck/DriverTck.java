package com.myiot.edge.tck;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.connector.ConnectorSchema;
import com.myiot.contracts.driver.DriverManifest;
import com.myiot.contracts.driver.DriverManifestValidator;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.edgeconfig.EdgeConfigValidator;
import com.myiot.contracts.edgeconfig.PackCatalog;
import com.myiot.contracts.payload.TagType;
import com.myiot.edge.common.driver.DeviceContext;
import com.myiot.edge.common.driver.DriverLoader;
import com.myiot.edge.spi.CollectorDriver;
import com.myiot.edge.spi.DriverException;
import com.myiot.edge.spi.SampleSink;
import com.myiot.edge.spi.TagDescriptor;
import com.myiot.edge.spi.TagSample;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.jar.JarFile;
import java.util.stream.Collectors;

/**
 * 드라이버 적합성 시험 (B05 (7) 자동 검사, 계약 2.0·수집 SPI 2). 풀린 드라이버 팩을 수집 호스트와 같은 격리 클래스 로더로 올려 본다.
 * <pre>
 * T1 driver.yaml 검사 (DriverManifestValidator: apiVersion iiot/v2, spiVersion "2", review.reviewers, minHostVer는 --host-ver 기준),
 *    capabilities 등 2.0에서 없앤 키가 없음
 * TS schema/connector.schema.json 필수, 커넥터 스키마 프로파일 v1 준수 (계약 ConnectorSchema, B16-2·D-4).
 *    예시 장치(--device, 보통 src/tck/device.yaml) 필수: 계약 2.0 구조 검사 + 공통 검사 + 이 스키마를 통과해야 한다
 * T2 lib/*.jar, SPI 미포함, SBOM
 * T3 ServiceLoader로 팩토리 1개, name = driver.yaml name, spiVersion = "2"
 * T4 격리: 드라이버 로더에서 호스트 라이브러리가 보이지 않음
 * T5 create(ctx) · describe() · mode() (설정 태그 전부 선언, 타입 유효, mode = driver.yaml)
 * T6 connect(): 성공하거나 DriverException으로 30초 안에 끝남. 성공하면 poll()/subscribe() 계약
 * T7 읽기 전용 (B16-5): 드라이버 클래스에 SPI 1의 write/heartbeat 같은 쓰기 메서드가 남아 있으면 실패
 * T8 close() 두 번, close() 뒤 드라이버가 만든 스레드가 남지 않음 (non-daemon은 실패, daemon은 경고)
 * T9 금지 API 바이트코드 검사 (드라이버 자신의 jar는 실패, 의존 jar는 경고)
 * </pre>
 * 하나라도 FAIL이면 종료 코드 1.
 */
public final class DriverTck {
    public static final String DEFAULT_HOST_VER = "3.0.0";
    static final long CONNECT_TIMEOUT_S = 30;
    static final long THREAD_GRACE_MS = 10_000;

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

    /** 시험 전체. device가 null이면 이름에서 만든 가짜 장치(닿지 않는 주소)를 쓴다. */
    public DriverTck run(Path dir, Path device, String hostVer) {
        // T1
        DriverManifest m;
        try {
            m = DriverManifestValidator.parse(Files.readString(dir.resolve("driver.yaml")));
        } catch (Exception e) {
            fail("T1", "driver.yaml unreadable: " + e.getMessage());
            return this;
        }
        List<String> errs = new ArrayList<>(DriverManifestValidator.validate(m, null, hostVer));
        errs.addAll(removedKeys(dir));
        if (errs.isEmpty()) pass("T1", "driver.yaml valid: " + m.name() + "@" + m.version() + " mode=" + m.mode() + " spi=" + m.spiVersion());
        else errs.forEach(e -> fail("T1", "driver.yaml: " + e));
        if (m.name() == null) return this;

        // TS
        ConnectorSchema schema = schema(dir);
        EdgeConfig.Device dev = exampleDevice(m.name(), schema, device);

        // T2
        List<Path> jars;
        try {
            jars = DriverLoader.jars(dir);
        } catch (IOException e) {
            fail("T2", e.getMessage());
            return this;
        }
        List<Path> own = new ArrayList<>();
        for (Path j : jars) {
            try (JarFile jf = new JarFile(j.toFile())) {
                if (jf.getEntry("com/myiot/edge/spi/CollectorDriverFactory.class") != null) fail("T2", j.getFileName() + " contains SPI classes (SPI is provided by the host)");
                if (jf.getEntry("META-INF/services/com.myiot.edge.spi.CollectorDriverFactory") != null) own.add(j);
            } catch (IOException e) {
                fail("T2", "unreadable jar " + j.getFileName() + ": " + e.getMessage());
            }
        }
        pass("T2", jars.size() + " jar(s) in lib/, driver jar(s): " + own.stream().map(p -> p.getFileName().toString()).toList());
        if (!Files.exists(dir.resolve("sbom.cdx.json"))) warn("T2", "sbom.cdx.json missing (required for review)");
        if (own.isEmpty()) fail("T3", "no jar registers META-INF/services/com.myiot.edge.spi.CollectorDriverFactory");

        // T9 (적재 전에: 정적 검사)
        scan(jars, own);

        // T3
        DriverLoader.Loaded loaded;
        try {
            loaded = DriverLoader.load(dir, m.name());
        } catch (Exception e) {
            fail("T3", "factory: " + e.getMessage());
            return this;
        }
        try (loaded) {
            String spi = DriverManifest.SPI_VERSION;
            if (!spi.equals(loaded.factory().spiVersion())) fail("T3", "spiVersion() = " + loaded.factory().spiVersion() + " (want " + spi + ")");
            else pass("T3", "factory " + loaded.factory().getClass().getName() + " name=" + loaded.factory().name() + " spiVersion=" + spi);

            // T4
            boolean leak = false;
            for (String hostClass : List.of("com.myiot.contracts.Json", "com.fasterxml.jackson.databind.ObjectMapper",
                    "org.slf4j.LoggerFactory", "com.myiot.edge.common.driver.DriverLoader")) {
                try {
                    Class<?> c = Class.forName(hostClass, false, loaded.loader());
                    if (c.getClassLoader() != loaded.loader()) {
                        fail("T4", "host class visible to driver: " + hostClass);
                        leak = true;
                    }
                } catch (ClassNotFoundException | LinkageError expected) {
                    // 보이지 않아야 한다 (드라이버가 자기 사본을 넣었으면 자기 로더에서 온다)
                }
            }
            if (!leak) pass("T4", "isolated: host libraries are not visible, SPI comes from the host");
            if (dev != null) behaviour(m, loaded, dev);
        }
        return this;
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
                fail("T9", "cannot scan " + j.getFileName() + ": " + e.getMessage());
                continue;
            }
            if (own.contains(j)) {
                for (BytecodeScanner.Finding x : f) {
                    fail("T9", "forbidden API in " + j.getFileName() + ": " + x);
                    ownClean = false;
                }
            } else if (!f.isEmpty()) {
                depFindings += f.size();
                Set<String> rules = f.stream().map(BytecodeScanner.Finding::rule).collect(Collectors.toCollection(java.util.TreeSet::new));
                depSamples.add(j.getFileName() + " " + rules);
            }
        }
        if (ownClean) pass("T9", "no forbidden API in driver jar(s)");
        if (depFindings > 0) warn("T9", depFindings + " forbidden-API reference(s) in dependency jars (review with SBOM): " + depSamples);
    }

    /** 2.0에서 없앤 driver.yaml 키 (B16-5). */
    static List<String> removedKeys(Path dir) {
        List<String> e = new ArrayList<>();
        try {
            JsonNode n = Yaml.MAPPER.readTree(Files.readString(dir.resolve(BundleSpec.DRIVER_FILE)));
            if (n != null && n.has("capabilities")) e.add("capabilities is removed in iiot/v2 (collector drivers are read-only)");
            if (n != null && n.path("review").has("level")) e.add("review.level is removed in iiot/v2; use review.reviewers");
        } catch (Exception x) {
            e.add("unreadable: " + x.getMessage());
        }
        return e;
    }

    /** TS: 스키마 존재·프로파일 v1. 없거나 어기면 FAIL, null. */
    ConnectorSchema schema(Path dir) {
        Path f = dir.resolve(BundleSpec.CONNECTOR_SCHEMA_FILE);
        if (!Files.isRegularFile(f)) {
            fail("TS", BundleSpec.CONNECTOR_SCHEMA_FILE + " missing (required for every pack, D-4)");
            return null;
        }
        try {
            ConnectorSchema s = ConnectorSchema.parse(Files.readString(f));
            pass("TS", BundleSpec.CONNECTOR_SCHEMA_FILE + " follows connector schema profile v1");
            return s;
        } catch (IllegalArgumentException | IOException e) {
            fail("TS", e.getMessage());
            return null;
        }
    }

    /**
     * TS: 예시 장치를 최소 엣지 설정(drivers: [name])에 넣어 계약 2.0 검사(구조·공통·팩 스키마)를 돌린다.
     * 예시가 없거나 통과하지 못하면 FAIL. 행동 시험(T5–T8)에 쓸 장치를 돌려준다 (읽지 못하면 null).
     */
    EdgeConfig.Device exampleDevice(String name, ConnectorSchema schema, Path devicePath) {
        if (devicePath == null || !Files.isRegularFile(devicePath)) {
            fail("TS", "example device config missing (src/tck/device.yaml, --device): required to check the schema");
            return null;
        }
        JsonNode dev;
        try {
            dev = Yaml.MAPPER.readTree(Files.readString(devicePath));
        } catch (Exception e) {
            fail("TS", "device config unreadable: " + e.getMessage());
            return null;
        }
        if (dev == null || !dev.isObject()) {
            fail("TS", "device config must be a mapping");
            return null;
        }
        ObjectNode d = ((ObjectNode) dev).deepCopy();
        d.remove("command"); // 명령 영역은 명령 링크의 몫 (cmdlink-tck)
        String yaml = configYaml(name, d);
        PackCatalog catalog = new PackCatalog(Map.of(name, new PackCatalog.Pack(name, null, schema)), Map.of());
        List<String> errs = EdgeConfigValidator.check(yaml, null, catalog);
        if (errs.isEmpty()) pass("TS", "example device " + d.path("deviceId").asText() + " passes contract 2.0 checks and the connector schema");
        else errs.forEach(e -> fail("TS", "example device: " + e));
        try {
            return Yaml.MAPPER.treeToValue(d, EdgeConfig.Device.class);
        } catch (Exception e) {
            fail("T5", "device config: " + e.getMessage());
            return null;
        }
    }

    static String configYaml(String driver, ObjectNode device) {
        ObjectNode c = Yaml.MAPPER.createObjectNode();
        c.put("apiVersion", EdgeConfig.API_VERSION);
        c.put("kind", EdgeConfig.KIND);
        c.put("edgeNodeId", "TCK-EDGE-001");
        c.put("groupId", "TCK-GROUP");
        c.put("ring", BundleSpec.RINGS.get(0));
        c.put("brokerUrl", "mqtts://tck.local:8883");
        c.putArray("profiles").add("core");
        c.putArray("drivers").addObject().put("name", driver);
        ArrayNode devs = c.putArray("devices");
        devs.add(device);
        return Yaml.write(c);
    }

    private void behaviour(DriverManifest m, DriverLoader.Loaded loaded, EdgeConfig.Device dev) {
        Path work;
        try {
            work = Files.createTempDirectory("tck-work");
        } catch (IOException e) {
            fail("T5", e.toString());
            return;
        }
        DeviceContext ctx = DeviceContext.of(dev, work);
        Set<Thread> before = Thread.getAllStackTraces().keySet();
        ClassLoader prev = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(loaded.loader());
        ExecutorService ex = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "tck-call");
            t.setDaemon(true);
            t.setContextClassLoader(loaded.loader());
            return t;
        });
        CollectorDriver d = null;
        try {
            // T5
            try {
                d = loaded.factory().create(ctx);
            } catch (Throwable t) {
                fail("T5", "create() threw " + t);
                return;
            }
            if (d == null) {
                fail("T5", "create() returned null");
                return;
            }
            List<TagDescriptor> desc = d.describe();
            if (desc == null) fail("T5", "describe() returned null");
            else {
                Set<String> names = desc.stream().map(TagDescriptor::tag).collect(Collectors.toSet());
                List<String> missing = ctx.tags().stream().map(t -> t.tag()).filter(t -> !names.contains(t)).toList();
                if (!missing.isEmpty()) fail("T5", "describe() misses configured tags " + missing);
                for (TagDescriptor td : desc) if (!validType(td.type())) fail("T5", "describe(): invalid type " + td.type() + " for " + td.tag());
                if (missing.isEmpty()) pass("T5", "describe(): " + desc.size() + " tag(s)");
            }
            String want = m.mode() == null ? "" : m.mode().toUpperCase();
            if (d.mode() == null || !d.mode().name().equals(want)) fail("T5", "mode() = " + d.mode() + " but driver.yaml says " + m.mode());
            else pass("T5", "mode() = " + d.mode());

            // T7
            List<String> leftovers = writeMethods(d.getClass());
            if (leftovers.isEmpty()) pass("T7", "read-only: no write methods (SPI " + DriverManifest.SPI_VERSION + ")");
            else fail("T7", "collector drivers are read-only (B16-5); remove " + leftovers + " (PLC writes belong to command link packs)");

            // T6
            CollectorDriver drv = d;
            Throwable err = call(ex, () -> {
                drv.connect();
                return null;
            }, CONNECT_TIMEOUT_S);
            if (err == null) {
                pass("T6", "connect() succeeded");
                contract(ex, drv, desc, ctx.scanIntervalMs());
            } else if (err instanceof DriverException de) {
                pass("T6", "connect() failed with DriverException(reason=" + de.reason() + ") as required");
            } else if (err instanceof TimeoutException) {
                fail("T6", "connect() did not return within " + CONNECT_TIMEOUT_S + "s");
            } else {
                fail("T6", "connect() must fail with DriverException, threw " + err);
            }
            if (drv.health() == null) fail("T6", "health() returned null");
        } finally {
            // T8
            if (d != null) {
                CollectorDriver drv = d;
                Throwable c1 = call(ex, () -> {
                    drv.close();
                    return null;
                }, 15);
                Throwable c2 = call(ex, () -> {
                    drv.close();
                    return null;
                }, 15);
                if (c1 != null || c2 != null) fail("T8", "close() threw " + (c1 != null ? c1 : c2));
                else pass("T8", "close() twice without error");
            }
            ex.shutdownNow();
            Thread.currentThread().setContextClassLoader(prev);
            threads(before, loaded.loader());
        }
    }

    private void contract(ExecutorService ex, CollectorDriver d, List<TagDescriptor> desc, int scanMs) {
        Set<String> names = desc == null ? Set.of() : desc.stream().map(TagDescriptor::tag).collect(Collectors.toSet());
        Set<String> qualities = Set.of("GOOD", "UNCERTAIN", "BAD");
        List<TagSample> got = new CopyOnWriteArrayList<>();
        if (d.mode() == CollectorDriver.Mode.POLL) {
            for (int i = 0; i < 3; i++) {
                Object[] box = new Object[1];
                Throwable e = call(ex, () -> {
                    box[0] = d.poll();
                    return null;
                }, 15);
                if (e != null) {
                    if (e instanceof DriverException) warn("T6", "poll() DriverException: " + e.getMessage());
                    else fail("T6", "poll() must fail with DriverException, threw " + e);
                    return;
                }
                @SuppressWarnings("unchecked") List<TagSample> l = (List<TagSample>) box[0];
                if (l == null) {
                    fail("T6", "poll() returned null");
                    return;
                }
                got.addAll(l);
            }
        } else {
            Throwable e = call(ex, () -> {
                d.subscribe(new SampleSink() {
                    @Override
                    public void accept(TagSample s) { got.add(s); }

                    @Override
                    public void disconnected(String reason) { }
                });
                return null;
            }, 15);
            if (e != null) {
                fail("T6", "subscribe() threw " + e);
                return;
            }
            try {
                Thread.sleep(Math.max(1000, 3L * scanMs));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        for (TagSample s : got) {
            if (!names.contains(s.tag())) fail("T6", "sample for undeclared tag " + s.tag());
            if (!qualities.contains(s.quality())) fail("T6", "invalid quality " + s.quality() + " for " + s.tag());
            if (s.value() != null && !(s.value() instanceof Number || s.value() instanceof Boolean || s.value() instanceof String))
                fail("T6", "value of " + s.tag() + " must be Number, Boolean or String: " + s.value().getClass().getName());
        }
        pass("T6", d.mode() + " contract: " + got.size() + " sample(s) checked");
    }

    /** SPI 1의 쓰기 메서드 흔적 (write(…), heartbeat(long)). 드라이버 클래스와 상위 클래스의 public 메서드를 본다. */
    static List<String> writeMethods(Class<?> c) {
        List<String> out = new ArrayList<>();
        for (java.lang.reflect.Method mt : c.getMethods()) {
            if (mt.getDeclaringClass() == Object.class) continue;
            String n = mt.getName();
            if (n.equals("write") || n.equals("heartbeat")) out.add(mt.getDeclaringClass().getSimpleName() + "." + n + "(" + mt.getParameterCount() + ")");
        }
        return out;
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

    private void threads(Set<Thread> before, ClassLoader driverLoader) {
        long until = System.currentTimeMillis() + THREAD_GRACE_MS;
        List<Thread> left;
        do {
            left = Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> !before.contains(t) && t.isAlive() && t.getContextClassLoader() == driverLoader && !t.getName().equals("tck-call"))
                    .toList();
            if (left.stream().noneMatch(t -> !t.isDaemon())) break;
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        } while (System.currentTimeMillis() < until);
        List<String> nonDaemon = left.stream().filter(t -> !t.isDaemon()).map(Thread::getName).toList();
        List<String> daemon = left.stream().filter(Thread::isDaemon).map(Thread::getName).toList();
        if (!nonDaemon.isEmpty()) fail("T8", "threads left after close(): " + nonDaemon);
        else pass("T8", "no non-daemon thread left after close()");
        if (!daemon.isEmpty()) warn("T8", "daemon threads left after close() (shared library pools?): " + daemon);
    }

    static boolean validType(String t) {
        if (t == null) return false;
        String u = t.trim().toUpperCase();
        if (Set.of("UINT16", "UINT32", "UINT64", "INT16").contains(u)) return true;
        try {
            TagType.of(t);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    public static void main(String[] a) throws Exception {
        Path dir = null;
        Path device = null;
        Path report = null;
        String hostVer = DEFAULT_HOST_VER;
        for (int i = 0; i < a.length; i++) {
            switch (a[i]) {
                case "--driver-dir" -> dir = Path.of(a[++i]);
                case "--device" -> device = Path.of(a[++i]);
                case "--report" -> report = Path.of(a[++i]);
                case "--host-ver" -> hostVer = a[++i];
                default -> {
                    System.err.println("usage: driver-tck --driver-dir <unpacked pack> [--device device.yaml] [--report file] [--host-ver " + DEFAULT_HOST_VER + "]");
                    System.exit(2);
                }
            }
        }
        if (dir == null) {
            System.err.println("--driver-dir required");
            System.exit(2);
        }
        DriverTck t = new DriverTck().run(dir, device, hostVer);
        StringBuilder sb = new StringBuilder("driver-tck " + dir + "\n");
        t.lines().forEach(l -> sb.append(l).append('\n'));
        long f = t.lines().stream().filter(l -> l.level() == Level.FAIL).count();
        long w = t.lines().stream().filter(l -> l.level() == Level.WARN).count();
        sb.append(f == 0 ? "TCK RESULT: PASS" : "TCK RESULT: FAIL").append(" (fail ").append(f).append(", warn ").append(w).append(")\n");
        System.out.print(sb);
        if (report != null) {
            Files.createDirectories(report.toAbsolutePath().getParent());
            Files.writeString(report, sb.toString());
        }
        System.exit(f == 0 ? 0 : 1);
    }
}

package com.myiot.edge.collector.host;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.edge.common.EdgeVersion;
import com.myiot.edge.common.driver.DeviceContext;
import com.myiot.edge.common.driver.DriverLoader;
import com.myiot.edge.spi.CollectorDriver;
import com.myiot.edge.spi.CollectorDriverFactory;
import com.myiot.edge.spi.TagSample;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 드라이버 격리 클래스 로더 (B05 (2) MUST, INTERFACES §1.4): 부모에는 SPI와 JDK만 보인다. */
class DriverIsolationTest {
    static final String FACTORY = """
            package fake;
            import com.myiot.edge.spi.*;
            import java.util.List;
            public class FakeFactory implements CollectorDriverFactory {
                public String name() { return "fake"; }
                public String spiVersion() { return "1"; }
                public CollectorDriver create(DriverContext ctx) {
                    return new CollectorDriver() {
                        public void connect() {}
                        public List<TagDescriptor> describe() { return List.of(new TagDescriptor("v", "String", null)); }
                        public Mode mode() { return Mode.POLL; }
                        // 호스트에도 같은 이름의 클래스가 있다. 드라이버는 자기 사본을 써야 한다
                        public List<TagSample> poll() { return List.of(TagSample.good("v", com.myiot.edge.common.EdgeVersion.version())); }
                        public DriverHealth health() { return new DriverHealth(true, null, 0, "1"); }
                        public void close() {}
                    };
                }
            }
            """;
    static final String OWN_COPY = """
            package com.myiot.edge.common;
            public final class EdgeVersion { public static String version() { return "driver-copy"; } }
            """;
    static final String LEAKY = """
            package fake;
            import com.myiot.edge.spi.*;
            public class LeakyFactory implements CollectorDriverFactory {
                public String name() { return "leaky"; }
                public String spiVersion() { return "1"; }
                public CollectorDriver create(DriverContext ctx) {
                    com.myiot.contracts.Json.write("host class"); // 호스트 라이브러리는 보이지 않아야 한다
                    return null;
                }
            }
            """;

    static final EdgeConfig.Device DEV = Yaml.read("""
            deviceId: PLC-09
            connector: fake
            tags: [ { tag: v, type: String } ]
            """, EdgeConfig.Device.class);

    @Test
    void driverSeesOnlySpiAndJdk(@TempDir Path tmp) throws Exception {
        Path pack = DriverPacks.build(tmp, "fake", Map.of("fake/FakeFactory.java", FACTORY,
                "com/myiot/edge/common/EdgeVersion.java", OWN_COPY, "fake/LeakyFactory.java", LEAKY),
                List.of("fake.FakeFactory", "fake.LeakyFactory"));
        try (DriverLoader.Loaded l = DriverLoader.load(pack, "fake")) {
            CollectorDriverFactory f = l.factory();
            assertEquals("fake", f.name());
            assertSame(l.loader(), f.getClass().getClassLoader(), "팩토리는 드라이버 전용 로더에서 온다");
            // SPI는 호스트와 같은 클래스 (형변환이 된다)
            assertSame(CollectorDriverFactory.class, Class.forName(CollectorDriverFactory.class.getName(), false, l.loader()));
            // 호스트 라이브러리는 보이지 않는다
            assertThrows(ClassNotFoundException.class, () -> Class.forName("com.fasterxml.jackson.databind.ObjectMapper", false, l.loader()));
            assertThrows(ClassNotFoundException.class, () -> Class.forName("org.springframework.boot.SpringApplication", false, l.loader()));
            assertThrows(ClassNotFoundException.class, () -> Class.forName(HostRuntime.class.getName(), false, l.loader()));
            // JDK는 보인다
            assertSame(java.sql.Timestamp.class, Class.forName("java.sql.Timestamp", false, l.loader()));
            // 이름이 같은 클래스는 드라이버 사본을 쓴다 (호스트 라이브러리와 버전이 달라도 충돌하지 않는다)
            Class<?> own = Class.forName(EdgeVersion.class.getName(), false, l.loader());
            assertNotSame(EdgeVersion.class, own);
            CollectorDriver d = f.create(DeviceContext.of(DEV, tmp.resolve("work")));
            List<TagSample> s = d.poll();
            assertEquals("driver-copy", s.get(0).value());
        }
        try (DriverLoader.Loaded l = DriverLoader.load(pack, "leaky")) {
            assertThrows(NoClassDefFoundError.class, () -> l.factory().create(DeviceContext.of(DEV, null)),
                    "드라이버가 호스트 클래스에 접근하면 실패한다");
        }
    }

    @Test
    void exactlyOneFactoryWithTheRequestedName(@TempDir Path tmp) throws Exception {
        Path pack = DriverPacks.build(tmp, "fake", Map.of("fake/FakeFactory.java", FACTORY,
                "fake/FakeFactory2.java", FACTORY.replace("class FakeFactory", "class FakeFactory2"),
                "com/myiot/edge/common/EdgeVersion.java", OWN_COPY), List.of("fake.FakeFactory", "fake.FakeFactory2"));
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> DriverLoader.load(pack, "fake"));
        assertTrue(e.getMessage().contains("more than one"), e.getMessage());
        IllegalStateException e2 = assertThrows(IllegalStateException.class, () -> DriverLoader.load(pack, "xgt"));
        assertTrue(e2.getMessage().contains("no CollectorDriverFactory named 'xgt'"), e2.getMessage());
    }
}

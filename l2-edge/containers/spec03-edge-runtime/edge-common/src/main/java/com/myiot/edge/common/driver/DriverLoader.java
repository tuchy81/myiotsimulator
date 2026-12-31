package com.myiot.edge.common.driver;

import com.myiot.edge.spi.CollectorDriverFactory;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.stream.Stream;

/**
 * 드라이버 팩 적재 (B05 (2), INTERFACES §1.4). {@code <팩>/lib/*.jar}를 전용 {@link URLClassLoader}로 올리고
 * {@code ServiceLoader<CollectorDriverFactory>}로 이름이 같은 팩토리 하나를 찾는다.
 * 부모는 {@link SpiOnlyClassLoader}: JDK(플랫폼 로더)와 SPI 패키지만 보이고 호스트의 라이브러리(Spring, Jackson, HiveMQ, 계약 등)는 보이지 않는다.
 * 그래서 드라이버가 호스트와 다른 버전의 라이브러리를 넣어도 충돌하지 않는다. 수집 호스트와 driver-tck가 같은 코드를 쓴다.
 */
public final class DriverLoader {
    public static final String SPI_PACKAGE = "com.myiot.edge.spi.";

    /** 적재 결과. close()하면 클래스 로더를 닫는다. */
    public record Loaded(CollectorDriverFactory factory, URLClassLoader loader, List<Path> jars) implements AutoCloseable {
        @Override
        public void close() {
            try {
                loader.close();
            } catch (IOException ignored) {
                // 종료 중
            }
        }
    }

    private DriverLoader() {}

    /** lib/ 아래 jar 목록 (이름 순). */
    public static List<Path> jars(Path driverDir) throws IOException {
        Path lib = driverDir.resolve("lib");
        if (!Files.isDirectory(lib)) throw new IOException("driver lib directory missing: " + lib);
        try (Stream<Path> s = Files.list(lib)) {
            List<Path> out = s.filter(p -> p.getFileName().toString().endsWith(".jar")).sorted().toList();
            if (out.isEmpty()) throw new IOException("no jar in " + lib);
            return out;
        }
    }

    /** 드라이버 전용 클래스 로더 (부모 = SPI + JDK). */
    public static URLClassLoader classLoader(List<Path> jars, String name) throws IOException {
        List<URL> urls = new ArrayList<>();
        for (Path j : jars) urls.add(j.toUri().toURL());
        return new URLClassLoader("driver-" + name, urls.toArray(URL[]::new), new SpiOnlyClassLoader());
    }

    /**
     * 팩 디렉터리에서 이름이 {@code name}인 팩토리를 찾는다. 없거나 둘 이상이면 IllegalStateException (컨테이너 하나에 드라이버 하나, MUST).
     */
    public static Loaded load(Path driverDir, String name) throws IOException {
        List<Path> jars = jars(driverDir);
        URLClassLoader cl = classLoader(jars, name);
        try {
            List<CollectorDriverFactory> found = new ArrayList<>();
            List<String> names = new ArrayList<>();
            try {
                for (CollectorDriverFactory f : ServiceLoader.load(CollectorDriverFactory.class, cl)) {
                    names.add(f.name());
                    if (name.equals(f.name())) found.add(f);
                }
            } catch (ServiceConfigurationError e) {
                throw new IllegalStateException("cannot instantiate driver factory: " + e.getMessage(), e);
            }
            if (found.isEmpty()) throw new IllegalStateException("no CollectorDriverFactory named '" + name + "' in " + driverDir + " (found " + names + ")");
            if (found.size() > 1) throw new IllegalStateException("more than one CollectorDriverFactory named '" + name + "'");
            return new Loaded(found.get(0), cl, jars);
        } catch (RuntimeException e) {
            cl.close();
            throw e;
        }
    }

    /**
     * 드라이버 클래스 로더의 부모. 플랫폼 로더(JDK)에 위임하고, {@code com.myiot.edge.spi.*}만 호스트 로더에서 가져온다.
     * 리소스도 JDK 것만 보인다 (호스트의 META-INF/services가 드라이버 쪽 ServiceLoader에 섞이지 않게).
     */
    public static final class SpiOnlyClassLoader extends ClassLoader {
        private final ClassLoader host = CollectorDriverFactory.class.getClassLoader();

        static {
            registerAsParallelCapable();
        }

        public SpiOnlyClassLoader() {
            super("driver-spi-only", ClassLoader.getPlatformClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith(SPI_PACKAGE)) {
                Class<?> c = host.loadClass(name);
                if (resolve) resolveClass(c);
                return c;
            }
            return super.loadClass(name, resolve);
        }

        @Override
        public URL getResource(String name) {
            return getParent().getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            Enumeration<URL> e = getParent().getResources(name);
            return e == null ? Collections.emptyEnumeration() : e;
        }
    }
}

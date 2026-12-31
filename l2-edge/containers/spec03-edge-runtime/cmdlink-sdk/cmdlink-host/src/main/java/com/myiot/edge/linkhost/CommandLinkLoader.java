package com.myiot.edge.linkhost;

import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.cmdlink.CommandLinkManifest;
import com.myiot.contracts.cmdlink.CommandLinkManifestValidator;
import com.myiot.edge.cmdlink.CommandLinkFactory;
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
 * 명령 링크 팩 적재 (B16-4, INTERFACES-v2.3 §4). {@code /opt/iiot/cmdlinks/{name}/}의 {@code cmdlink.yaml}을 다시 검사하고
 * {@code lib/*.jar}를 전용 {@link URLClassLoader}로 올려 {@code ServiceLoader<CommandLinkFactory>}에서 이름이 같은 팩토리 하나를 찾는다.
 * 부모는 {@link SpiOnlyClassLoader}: JDK(플랫폼 로더)와 명령 링크 SPI 패키지({@code com.myiot.edge.cmdlink})만 보인다.
 * C04(cmd-agent)와 cmdlink-tck가 같은 코드를 쓴다.
 */
public final class CommandLinkLoader {
    /** SPI 패키지 (이 패키지의 클래스만 호스트에서 가져온다. 하위 패키지는 아니다). */
    public static final String SPI_PACKAGE = "com.myiot.edge.cmdlink";
    public static final String MANIFEST_FILE = BundleSpec.CMDLINK_FILE;

    /** 적재 결과. close()하면 클래스 로더를 닫는다. */
    public record Loaded(CommandLinkManifest manifest, CommandLinkFactory factory, URLClassLoader loader, List<Path> jars)
            implements AutoCloseable {
        @Override
        public void close() {
            try {
                loader.close();
            } catch (IOException ignored) {
                // 종료 중
            }
        }
    }

    private CommandLinkLoader() {}

    /** lib/ 아래 jar 목록 (이름 순). */
    public static List<Path> jars(Path linkDir) throws IOException {
        Path lib = linkDir.resolve("lib");
        if (!Files.isDirectory(lib)) throw new IOException("command link lib directory missing: " + lib);
        try (Stream<Path> s = Files.list(lib)) {
            List<Path> out = s.filter(p -> p.getFileName().toString().endsWith(".jar")).sorted().toList();
            if (out.isEmpty()) throw new IOException("no jar in " + lib);
            return out;
        }
    }

    /** cmdlink.yaml을 읽고 검사한다 (cmdVer: 이 C04의 버전, minCmdVer 비교). 어기면 IllegalStateException(사유 목록). */
    public static CommandLinkManifest manifest(Path linkDir, String expectedName, String cmdVer) throws IOException {
        Path f = linkDir.resolve(MANIFEST_FILE);
        if (!Files.isRegularFile(f)) throw new IOException(MANIFEST_FILE + " missing in " + linkDir);
        CommandLinkManifest m = CommandLinkManifestValidator.parse(Files.readString(f));
        List<String> errs = CommandLinkManifestValidator.validate(m, expectedName, cmdVer);
        if (!errs.isEmpty()) throw new IllegalStateException(MANIFEST_FILE + " of " + expectedName + ": " + String.join("; ", errs));
        return m;
    }

    /** 명령 링크 전용 클래스 로더 (부모 = 명령 링크 SPI + JDK). */
    public static URLClassLoader classLoader(List<Path> jars, String name) throws IOException {
        List<URL> urls = new ArrayList<>();
        for (Path j : jars) urls.add(j.toUri().toURL());
        return new URLClassLoader("cmdlink-" + name, urls.toArray(URL[]::new), new SpiOnlyClassLoader());
    }

    /**
     * 팩 디렉터리에서 이름이 {@code name}인 팩토리를 찾는다. cmdlink.yaml 검사 실패, 팩토리 없음·여럿, name·spiVersion 불일치면
     * IllegalStateException.
     */
    public static Loaded load(Path linkDir, String name, String cmdVer) throws IOException {
        CommandLinkManifest m = manifest(linkDir, name, cmdVer);
        if (!Files.isRegularFile(linkDir.resolve(BundleSpec.CONNECTOR_SCHEMA_FILE)))
            throw new IllegalStateException(name + ": " + BundleSpec.CONNECTOR_SCHEMA_FILE + " missing (D-4)");
        List<Path> jars = jars(linkDir);
        URLClassLoader cl = classLoader(jars, name);
        try {
            List<CommandLinkFactory> found = new ArrayList<>();
            List<String> names = new ArrayList<>();
            try {
                for (CommandLinkFactory f : ServiceLoader.load(CommandLinkFactory.class, cl)) {
                    names.add(f.name());
                    if (name.equals(f.name())) found.add(f);
                }
            } catch (ServiceConfigurationError e) {
                throw new IllegalStateException("cannot instantiate command link factory: " + e.getMessage(), e);
            }
            if (found.isEmpty()) throw new IllegalStateException("no CommandLinkFactory named '" + name + "' in " + linkDir + " (found " + names + ")");
            if (found.size() > 1) throw new IllegalStateException("more than one CommandLinkFactory named '" + name + "'");
            CommandLinkFactory f = found.get(0);
            if (!CommandLinkFactory.SPI_VERSION.equals(f.spiVersion()))
                throw new IllegalStateException(name + ": factory spiVersion " + f.spiVersion() + " not supported (want " + CommandLinkFactory.SPI_VERSION + ")");
            return new Loaded(m, f, cl, jars);
        } catch (RuntimeException e) {
            cl.close();
            throw e;
        }
    }

    /** SPI 패키지 바로 아래 클래스인가 ({@code com.myiot.edge.cmdlink.X}. {@code com.myiot.edge.cmdlink.x.Y}는 아니다). */
    static boolean isSpiClass(String className) {
        return className.startsWith(SPI_PACKAGE + ".") && className.indexOf('.', SPI_PACKAGE.length() + 1) < 0;
    }

    /**
     * 명령 링크 클래스 로더의 부모. 플랫폼 로더(JDK)에 위임하고, {@code com.myiot.edge.cmdlink.*}만 호스트 로더에서 가져온다.
     * 리소스도 JDK 것만 보인다 (호스트의 META-INF/services가 링크 쪽 ServiceLoader에 섞이지 않게).
     */
    public static final class SpiOnlyClassLoader extends ClassLoader {
        private final ClassLoader host = CommandLinkFactory.class.getClassLoader();

        static {
            registerAsParallelCapable();
        }

        public SpiOnlyClassLoader() {
            super("cmdlink-spi-only", ClassLoader.getPlatformClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (isSpiClass(name)) {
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

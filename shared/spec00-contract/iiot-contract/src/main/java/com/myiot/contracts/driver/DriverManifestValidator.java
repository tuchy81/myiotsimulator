package com.myiot.contracts.driver;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.Yaml;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** driver.yaml 검사 (계약 2.0). C15(Go)도 같은 규칙을 쓴다. */
public final class DriverManifestValidator {
    private static final Set<String> MODES = Set.of("poll", "subscribe");
    private static final Set<String> PROTOS = Set.of("tcp", "udp");
    public static final String SEMVER = "^\\d+\\.\\d+\\.\\d+([-+][0-9A-Za-z.-]+)?$";

    private DriverManifestValidator() {}

    public static DriverManifest parse(String yaml) {
        DriverManifest m = Yaml.read(yaml, DriverManifest.class);
        Boolean nat = nativeFlag(yaml);
        return nat == null ? m : new DriverManifest(m.apiVersion(), m.kind(), m.name(), m.version(), m.spiVersion(), m.minHostVer(),
                m.maker(), m.mode(), m.egress(), m.resources(), nat, m.review());
    }

    static Boolean nativeFlag(String yaml) {
        try {
            JsonNode n = Yaml.MAPPER.readTree(yaml);
            return n != null && n.has("native") ? n.get("native").asBoolean() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** hostVer: 번들이 고정한 수집 호스트 버전 (null이면 minHostVer 검사 생략). expectedName이 null이 아니면 이름 일치 검사. */
    public static List<String> validate(DriverManifest m, String expectedName, String hostVer) {
        List<String> e = new ArrayList<>();
        if (m == null) return List.of("empty driver.yaml");
        if (!DriverManifest.API_VERSION.equals(m.apiVersion())) e.add("apiVersion must be " + DriverManifest.API_VERSION);
        if (!DriverManifest.KIND.equals(m.kind())) e.add("kind must be " + DriverManifest.KIND);
        common(e, m.name(), expectedName, m.version(), m.egress(), m.nativeLibs());
        if (!DriverManifest.SPI_VERSION.equals(m.spiVersion())) e.add("spiVersion " + m.spiVersion() + " not supported (want " + DriverManifest.SPI_VERSION + ")");
        if (m.minHostVer() != null && hostVer != null && compareSemver(hostVer, m.minHostVer()) < 0)
            e.add("minHostVer " + m.minHostVer() + " > collector-host " + hostVer);
        if (m.mode() == null || !MODES.contains(m.mode())) e.add("mode must be poll|subscribe");
        if (m.resources() != null) {
            try {
                if (m.resources().cpus() != null && Double.parseDouble(m.resources().cpus()) > DriverManifest.MAX_CPUS)
                    e.add("resources.cpus exceeds " + DriverManifest.MAX_CPUS);
            } catch (NumberFormatException x) { e.add("resources.cpus invalid"); }
            if (m.resources().memory() != null) {
                long b = memoryBytes(m.resources().memory());
                if (b < 0) e.add("resources.memory invalid");
                else if (b > DriverManifest.MAX_MEMORY_BYTES) e.add("resources.memory exceeds 1g");
            }
        }
        if (m.review() == null || m.review().id() == null || m.review().id().isBlank()) e.add("review.id required");
        else if (m.review().reviewers() == null || m.review().reviewers() < 1) e.add("review.reviewers must be >= 1");
        return e;
    }

    /** 수집 드라이버·명령 링크 공통 항목 검사. */
    public static void common(List<String> e, String name, String expectedName, String version, List<DriverManifest.Egress> egress, Boolean nativeLibs) {
        if (!BundleSpec.isDriverName(name)) e.add("name invalid: " + name);
        else if (expectedName != null && !expectedName.equals(name)) e.add("name " + name + " does not match " + expectedName);
        if (version == null || !version.matches(SEMVER)) e.add("version must be semver: " + version);
        if (egress != null) for (DriverManifest.Egress g : egress) {
            if (g.proto() == null || !PROTOS.contains(g.proto())) e.add("egress proto must be tcp|udp");
            if (g.port() == null || g.port() < 1 || g.port() > 65535) e.add("egress port invalid: " + g.port());
        }
        if (Boolean.TRUE.equals(nativeLibs)) e.add("native libraries are not allowed");
    }

    /** "512m", "1g", "768M", "1024k", "1073741824" → 바이트. 형식 오류는 -1. */
    public static long memoryBytes(String s) {
        String t = s.trim().toLowerCase(Locale.ROOT);
        if (t.endsWith("b")) t = t.substring(0, t.length() - 1);
        long mul = 1;
        if (t.endsWith("k")) mul = 1024;
        else if (t.endsWith("m")) mul = 1024L * 1024;
        else if (t.endsWith("g")) mul = 1024L * 1024 * 1024;
        if (mul > 1) t = t.substring(0, t.length() - 1);
        try { return (long) (Double.parseDouble(t) * mul); } catch (NumberFormatException e) { return -1; }
    }

    public static int compareSemver(String a, String b) {
        String[] x = a.split("[-+]")[0].split("\\."), y = b.split("[-+]")[0].split("\\.");
        for (int i = 0; i < 3; i++) {
            int p = i < x.length ? Integer.parseInt(x[i]) : 0, q = i < y.length ? Integer.parseInt(y[i]) : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }
}

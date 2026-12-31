package com.myiot.edge.cmd;

import com.myiot.edge.cmdlink.CommandLinkFactory;
import com.myiot.edge.linkhost.CommandLinkLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 시작 때 올린 명령 링크 팩 (INTERFACES-v2.3 §4). {@code CMD_LINKS}의 각 이름에 대해 {@code {dir}/{name}/}의 cmdlink.yaml을 다시 검사하고
 * lib/*.jar를 전용 클래스 로더(부모 = 명령 링크 SPI + JDK)로 올린다. 실패한 링크는 이유와 함께 남기고 C04는 계속 뜬다
 * (그 링크를 쓰는 장치의 명령은 E_PLC_TIMEOUT, 헬스는 DOWN → C15 헬스 게이트가 그 링크만 직전 다이제스트로 되돌린다).
 */
public final class LinkRegistry implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(LinkRegistry.class);

    public record Entry(String name, String version, CommandLinkFactory factory, ClassLoader loader) {}

    private final Map<String, Entry> loaded = new LinkedHashMap<>();
    private final Map<String, String> failed = new LinkedHashMap<>();
    private final List<CommandLinkLoader.Loaded> handles = new ArrayList<>();

    /** names: CMD_LINKS를 쉼표로 나눈 것. */
    public static LinkRegistry load(Path dir, List<String> names, String cmdVer) {
        LinkRegistry r = new LinkRegistry();
        for (String name : names) {
            if (r.loaded.containsKey(name) || r.failed.containsKey(name)) continue;
            try {
                CommandLinkLoader.Loaded l = CommandLinkLoader.load(dir.resolve(name), name, cmdVer);
                r.handles.add(l);
                r.loaded.put(name, new Entry(name, l.manifest().version(), l.factory(), l.loader()));
                log.info("command link {}@{} loaded from {} ({} jar(s))", name, l.manifest().version(), dir.resolve(name), l.jars().size());
            } catch (Exception e) {
                r.failed.put(name, e.getMessage());
                log.error("command link {} not loaded: {}", name, e.getMessage());
            }
        }
        return r;
    }

    /** 이미 만든 팩토리로 (시험용). */
    public static LinkRegistry of(Map<String, CommandLinkFactory> factories) {
        LinkRegistry r = new LinkRegistry();
        factories.forEach((n, f) -> r.loaded.put(n, new Entry(n, "test", f, f.getClass().getClassLoader())));
        return r;
    }

    /** "a, b,,c" → [a, b, c]. */
    public static List<String> names(String csv) {
        List<String> out = new ArrayList<>();
        if (csv != null) for (String s : csv.split(",")) if (!s.isBlank()) out.add(s.trim());
        return out;
    }

    public Entry get(String name) {
        return name == null ? null : loaded.get(name);
    }

    public Map<String, Entry> loaded() {
        return Collections.unmodifiableMap(loaded);
    }

    /** 올리지 못한 링크 → 이유. */
    public Map<String, String> failed() {
        return Collections.unmodifiableMap(failed);
    }

    @Override
    public void close() {
        handles.forEach(CommandLinkLoader.Loaded::close);
    }
}

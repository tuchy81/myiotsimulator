package com.myiot.edge.uplink.flow;

import com.myiot.contracts.edgeconfig.EdgeConfig;
import java.util.ArrayList;
import java.util.List;

/**
 * 태그 그룹 (B02 config.uplink.tagGroups). 태그 이름은 정확히 같거나 접두어 와일드카드("weld/*")로 맞춘다.
 * 앞에 적은 그룹이 먼저다. 어느 그룹에도 없는 태그는 기본 그룹(realtime)이다.
 */
public final class TagGroups {
    public static final String REALTIME = "realtime";
    public static final String DEFERRED = "deferred";

    public record Group(String name, boolean deferred, boolean alwaysLive, List<String> patterns) {
        boolean matches(String tag) {
            for (String p : patterns) {
                if (p.endsWith("*") ? tag.startsWith(p.substring(0, p.length() - 1)) : p.equals(tag)) return true;
            }
            return false;
        }
    }

    public static final Group DEFAULT_GROUP = new Group("default", false, false, List.of());
    public static final TagGroups NONE = new TagGroups(List.of());

    private final List<Group> groups;

    public TagGroups(List<Group> groups) {
        this.groups = List.copyOf(groups);
    }

    public static TagGroups from(EdgeConfig.Uplink u) {
        if (u == null || u.tagGroups() == null) return NONE;
        List<Group> out = new ArrayList<>();
        for (EdgeConfig.TagGroup g : u.tagGroups()) {
            if (g == null || g.name() == null || g.tags() == null) continue;
            out.add(new Group(g.name(), DEFERRED.equalsIgnoreCase(g.tier()), Boolean.TRUE.equals(g.alwaysLive()), List.copyOf(g.tags())));
        }
        return new TagGroups(out);
    }

    public Group of(String tag) {
        for (Group g : groups) if (g.matches(tag)) return g;
        return DEFAULT_GROUP;
    }

    public List<Group> groups() {
        return groups;
    }
}

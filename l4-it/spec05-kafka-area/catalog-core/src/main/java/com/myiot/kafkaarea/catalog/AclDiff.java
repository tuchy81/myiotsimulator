package com.myiot.kafkaarea.catalog;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** 카탈로그 ACL 과 실제 ACL 의 차이 (스펙 05 K5). */
public final class AclDiff {
    public enum Kind { MISSING, EXTRA }

    public record Drift(Kind kind, AclRule rule) {}

    private AclDiff() {}

    public static List<Drift> diff(Collection<AclRule> expected, Collection<AclRule> actual) {
        Set<AclRule> exp = new TreeSet<>(expected), act = new TreeSet<>(actual);
        List<Drift> out = new ArrayList<>();
        for (AclRule r : exp) if (!act.contains(r)) out.add(new Drift(Kind.MISSING, r));
        for (AclRule r : act) if (!exp.contains(r)) out.add(new Drift(Kind.EXTRA, r));
        return out;
    }
}

package com.myiot.kafkaarea.catalog;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** 카탈로그 ACL 과 실제 ACL 의 차이 (스펙 05 K5, §5.1 "계정·권한"). */
public final class AclDiff {
    public enum Kind { MISSING, EXTRA }

    /** EXTRA 의 종류 (스펙 05 §5.1): 원본에 없는 계정의 ACL 인지, 원본에 있는 계정의 권한이 넓어진 것인지. */
    public static final String UNKNOWN_PRINCIPAL = "UNKNOWN_PRINCIPAL";
    public static final String WIDENED = "WIDENED";

    public record Drift(Kind kind, AclRule rule, String category) {
        public Drift(Kind kind, AclRule rule) {
            this(kind, rule, null);
        }
    }

    private AclDiff() {}

    public static List<Drift> diff(Collection<AclRule> expected, Collection<AclRule> actual) {
        Set<AclRule> exp = new TreeSet<>(expected), act = new TreeSet<>(actual);
        Set<String> known = exp.stream().map(AclRule::principal).collect(Collectors.toSet());
        List<Drift> out = new ArrayList<>();
        for (AclRule r : exp) if (!act.contains(r)) out.add(new Drift(Kind.MISSING, r, null));
        for (AclRule r : act) {
            if (!exp.contains(r)) out.add(new Drift(Kind.EXTRA, r, known.contains(r.principal()) ? WIDENED : UNKNOWN_PRINCIPAL));
        }
        return out;
    }
}

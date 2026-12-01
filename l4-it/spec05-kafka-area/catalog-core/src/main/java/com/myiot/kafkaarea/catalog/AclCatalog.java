package com.myiot.kafkaarea.catalog;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.Yaml;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.apache.kafka.common.acl.AclOperation;
import org.apache.kafka.common.resource.PatternType;
import org.apache.kafka.common.resource.ResourceType;

/** 계정·ACL 카탈로그 `catalog/acls.yaml` (스펙 05 §5). */
public record AclCatalog(List<Principal> principals) {
    public static final String SITE_VAR = "{site}";

    /** cluster 에 쓸 수 있는 값. 읽기 동작만 카탈로그로 줄 수 있다 (변경 권한은 카탈로그로 주지 않는다). */
    public static final Map<String, AclOperation> CLUSTER_OPS = Map.of(
            "describe", AclOperation.DESCRIBE, "describeConfigs", AclOperation.DESCRIBE_CONFIGS);

    public record Principal(String name, List<String> write, List<String> read, List<String> describe,
                            String group, List<String> groups, List<String> delete, List<String> cluster) {
        public Principal {
            delete = delete == null ? List.of() : List.copyOf(delete);
            cluster = cluster == null ? List.of() : List.copyOf(cluster);
            write = write == null ? List.of() : List.copyOf(write);
            read = read == null ? List.of() : List.copyOf(read);
            describe = describe == null ? List.of() : List.copyOf(describe);
            groups = groups == null ? List.of() : List.copyOf(groups);
        }

        public boolean perSite() {
            return name.contains(SITE_VAR);
        }

        /** group 과 groups 를 합친 목록. */
        public List<String> allGroups() {
            List<String> g = new ArrayList<>();
            if (group != null && !group.isBlank()) g.add(group);
            g.addAll(groups);
            return g;
        }

        Principal forSite(String site) {
            return new Principal(name.replace(SITE_VAR, site), sub(write, site), sub(read, site), sub(describe, site),
                    group == null ? null : group.replace(SITE_VAR, site), sub(groups, site), sub(delete, site), cluster);
        }

        private static List<String> sub(List<String> l, String site) {
            return l.stream().map(s -> s.replace(SITE_VAR, site)).toList();
        }

        Principal merge(Principal o) {
            return new Principal(name, union(write, o.write), union(read, o.read), union(describe, o.describe),
                    group != null ? group : o.group, union(groups, o.groups), union(delete, o.delete), union(cluster, o.cluster));
        }

        private static List<String> union(List<String> a, List<String> b) {
            Set<String> s = new LinkedHashSet<>(a);
            s.addAll(b);
            return List.copyOf(s);
        }
    }

    public AclCatalog {
        principals = principals == null ? List.of() : List.copyOf(principals);
    }

    public static AclCatalog parse(String yaml) {
        AclCatalog c = Yaml.read(yaml, AclCatalog.class);
        for (Principal p : c.principals()) {
            if (p.name() == null || p.name().isBlank()) throw new IllegalArgumentException("acls.yaml: principal name missing");
            for (String op : p.cluster()) {
                if (!CLUSTER_OPS.containsKey(op)) {
                    throw new IllegalArgumentException("acls.yaml: " + p.name() + ": cluster 에는 " + new TreeSet<>(CLUSTER_OPS.keySet()) + " 만 쓸 수 있습니다: " + op);
                }
            }
        }
        return c;
    }

    public static AclCatalog load(Path file) throws IOException {
        return parse(Files.readString(file));
    }

    /** 덧씌움을 합친다. 같은 이름의 주체는 권한을 합치고, 새 주체는 뒤에 붙인다. */
    public AclCatalog merge(AclCatalog overlay) {
        Map<String, Principal> m = new LinkedHashMap<>();
        for (Principal p : principals) m.merge(p.name(), p, Principal::merge);
        for (Principal p : overlay.principals()) m.merge(p.name(), p, Principal::merge);
        return new AclCatalog(new ArrayList<>(m.values()));
    }

    public Principal find(String name) {
        return principals.stream().filter(p -> p.name().equals(name)).findFirst().orElse(null);
    }

    /** 사이트 치환 뒤의 주체 목록 (사이트별 주체는 사이트마다 하나씩). */
    public List<Principal> resolve(Collection<String> sites) {
        List<Principal> out = new ArrayList<>();
        for (Principal p : principals) {
            if (p.perSite()) {
                for (String s : sites) out.add(p.forSite(IdRules.requireNodeId(s, "site")));
            } else {
                out.add(p);
            }
        }
        return out;
    }

    /** 사이트 하나에 딸린 주체(bridge-{site})만. */
    public List<Principal> sitePrincipals(String site) {
        IdRules.requireNodeId(site, "site");
        return principals.stream().filter(Principal::perSite).map(p -> p.forSite(site)).toList();
    }

    /** 카탈로그 → Kafka ACL. */
    public Set<AclRule> render(Collection<String> sites) {
        Set<AclRule> out = new TreeSet<>();
        for (Principal p : resolve(sites)) out.addAll(render(p));
        return out;
    }

    public Set<AclRule> renderSite(String site) {
        Set<AclRule> out = new TreeSet<>();
        for (Principal p : sitePrincipals(site)) out.addAll(render(p));
        return out;
    }

    /**
     * 주체 하나의 ACL. READ·WRITE 는 Kafka 에서 DESCRIBE 를 포함하므로 따로 넣지 않는다.
     * 쓰기 권한이 있는 주체에는 클러스터 IDEMPOTENT_WRITE 를 준다 (프로듀서 요구: acks=all, idempotence).
     */
    public static Set<AclRule> render(Principal p) {
        if (p.perSite()) throw new IllegalArgumentException("resolve {site} first: " + p.name());
        Set<AclRule> out = new TreeSet<>();
        for (String t : p.write()) out.add(resource(p.name(), ResourceType.TOPIC, t, AclOperation.WRITE));
        if (!p.write().isEmpty()) {
            out.add(AclRule.allow(p.name(), ResourceType.CLUSTER, AclRule.CLUSTER_NAME, PatternType.LITERAL, AclOperation.IDEMPOTENT_WRITE));
        }
        for (String t : p.read()) out.add(resource(p.name(), ResourceType.TOPIC, t, AclOperation.READ));
        for (String t : p.describe()) {
            out.add(resource(p.name(), ResourceType.TOPIC, t, AclOperation.DESCRIBE));
            out.add(resource(p.name(), ResourceType.TOPIC, t, AclOperation.DESCRIBE_CONFIGS));
            if ("*".equals(t)) {
                out.add(AclRule.allow(p.name(), ResourceType.GROUP, "*", PatternType.LITERAL, AclOperation.DESCRIBE));
                out.add(AclRule.allow(p.name(), ResourceType.CLUSTER, AclRule.CLUSTER_NAME, PatternType.LITERAL, AclOperation.DESCRIBE));
            }
        }
        for (String g : p.allGroups()) out.add(resource(p.name(), ResourceType.GROUP, g, AclOperation.READ));
        // v1.1: delete → 토픽 DELETE (레코드 삭제용, 스펙 05 §5 kafka-console-maint)
        for (String t : p.delete()) out.add(resource(p.name(), ResourceType.TOPIC, t, AclOperation.DELETE));
        // v1.1: cluster → 클러스터 읽기 동작 (describeConfigs: 브로커 설정 읽기 = 클러스터 기준 어긋남 검사)
        for (String op : p.cluster()) {
            out.add(AclRule.allow(p.name(), ResourceType.CLUSTER, AclRule.CLUSTER_NAME, PatternType.LITERAL, CLUSTER_OPS.get(op)));
        }
        return out;
    }

    /** "iiot.raw.*" → PREFIXED "iiot.raw.", "*" → LITERAL "*", 그 밖은 LITERAL. */
    static AclRule resource(String principal, ResourceType type, String name, AclOperation op) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException(principal + ": empty resource name");
        if (name.contains(SITE_VAR)) throw new IllegalArgumentException(principal + ": unresolved {site} in " + name);
        if ("*".equals(name)) return AclRule.allow(principal, type, "*", PatternType.LITERAL, op);
        if (name.endsWith("*")) {
            String prefix = name.substring(0, name.length() - 1);
            if (prefix.contains("*")) throw new IllegalArgumentException(principal + ": '*' is allowed only at the end: " + name);
            return AclRule.allow(principal, type, prefix, PatternType.PREFIXED, op);
        }
        if (name.contains("*")) throw new IllegalArgumentException(principal + ": '*' is allowed only at the end: " + name);
        return AclRule.allow(principal, type, name, PatternType.LITERAL, op);
    }
}

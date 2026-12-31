package com.myiot.kafkaarea.catalog;

import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.payload.ConnectionPackage;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;
import org.apache.kafka.common.acl.AclOperation;
import org.apache.kafka.common.acl.AclPermissionType;

/**
 * 운영 카탈로그 규칙 (스펙 05 §5, S5-12, 아키텍처 §11.3).
 * <ul>
 *   <li>dev-test 계정이 없어야 한다.</li>
 *   <li>iiot.cmd.request.* 쓰기 권한은 c10-command 만 가진다.</li>
 *   <li>kafka-console 은 읽기 전용이다 (READ, DESCRIBE, DESCRIBE_CONFIGS 만).</li>
 *   <li>kafka-console-maint 는 스펙이 적은 것만 가진다 (v1.1): iiot.device.birth.* 쓰기(+ IdempotentWrite),
 *       iiot.dlq.*·iiot.unmapped.* 삭제. 그 밖의 권한은 위반이다.</li>
 * </ul>
 */
public final class CatalogRules {
    public static final String DEV_PRINCIPAL = "dev-test";
    public static final String CMD_PRINCIPAL = "c10-command";
    public static final String CONSOLE_PRINCIPAL = "kafka-console";
    public static final String MAINT_PRINCIPAL = "kafka-console-maint";
    public static final String CMD_REQUEST_PREFIX = "iiot.cmd.request.";
    /** kafka-console-maint 에 허용되는 ACL 전부 (스펙 05 §5). principal 자리는 비워 둔다. */
    public static final java.util.Set<String> MAINT_ALLOWED = java.util.Set.of(
            "TOPIC|iiot.device.birth.|PREFIXED|WRITE", "TOPIC|iiot.dlq.|PREFIXED|DELETE", "TOPIC|iiot.unmapped.|PREFIXED|DELETE",
            "CLUSTER|" + AclRule.CLUSTER_NAME + "|LITERAL|IDEMPOTENT_WRITE");
    private static final java.util.Set<String> CONSOLE_READ_OPS = java.util.Set.of("READ", "DESCRIBE", "DESCRIBE_CONFIGS");
    /** 규칙 검사에서 사이트 치환에 쓰는 표본 사이트. */
    private static final String SAMPLE_SITE = "AAA-D00-P00";

    private CatalogRules() {}

    /** 카탈로그 파일에 대한 검사. 위반 문장 목록 (비어 있으면 통과). */
    public static List<String> productionViolations(AclCatalog catalog) {
        List<String> v = new ArrayList<>();
        for (AclCatalog.Principal p : catalog.principals()) {
            if (p.name().equals(DEV_PRINCIPAL) || p.name().startsWith("dev-")) {
                v.add("개발 전용 계정이 카탈로그에 있습니다: " + p.name());
            }
            if (p.name().equals("ANONYMOUS")) v.add("익명(PLAINTEXT) 계정이 카탈로그에 있습니다: ANONYMOUS");
        }
        v.addAll(ruleViolations(catalog.render(List.of(SAMPLE_SITE))));
        return v;
    }

    /** 실제 클러스터의 ACL(또는 렌더링 결과)에 대한 검사. */
    public static List<String> productionViolations(Collection<AclRule> rules) {
        List<String> v = new ArrayList<>();
        TreeSet<String> dev = new TreeSet<>();
        for (AclRule r : rules) if (r.principal().equals(DEV_PRINCIPAL) || r.principal().startsWith("dev-")) dev.add(r.principal());
        for (String d : dev) v.add("개발 전용 계정의 ACL 이 있습니다: " + d);
        v.addAll(ruleViolations(rules));
        return v;
    }

    private static List<String> ruleViolations(Collection<AclRule> rules) {
        TreeSet<String> v = new TreeSet<>();
        for (AclRule r : rules) {
            if (!AclPermissionType.ALLOW.name().equals(r.permission())) continue;
            if (r.principal().equals(MAINT_PRINCIPAL)
                    && !MAINT_ALLOWED.contains(r.resourceType() + "|" + r.resourceName() + "|" + r.patternType() + "|" + r.operation())) {
                v.add(MAINT_PRINCIPAL + " 계정에는 iiot.device.birth.* 쓰기와 iiot.dlq.*·iiot.unmapped.* 삭제만 줄 수 있습니다: "
                        + r.operation() + " " + r.resourceType() + " " + r.patternType() + " " + r.resourceName());
            }
            if (r.principal().equals(CONSOLE_PRINCIPAL) && !CONSOLE_READ_OPS.contains(r.operation())
                    && !("TOPIC".equals(r.resourceType()) && (r.operation().equals("WRITE") || r.operation().equals("ALL")))) {
                v.add(CONSOLE_PRINCIPAL + " 계정은 읽기 전용입니다: " + r.operation() + " " + r.resourceType() + " " + r.resourceName());
            }
            boolean writes = r.operation().equals(AclOperation.WRITE.name()) || r.operation().equals(AclOperation.ALL.name());
            if (!writes) continue;
            if (r.mayCoverTopicPrefix(CMD_REQUEST_PREFIX) && !r.principal().equals(CMD_PRINCIPAL)) {
                v.add("iiot.cmd.request.* 쓰기 권한은 " + CMD_PRINCIPAL + " 만 가질 수 있습니다: " + r.principal()
                        + " (" + r.patternType() + " " + r.resourceName() + ")");
            }
            if (r.principal().equals(CONSOLE_PRINCIPAL) && "TOPIC".equals(r.resourceType())) {
                v.add(CONSOLE_PRINCIPAL + " 계정에는 쓰기 권한을 줄 수 없습니다: " + r.resourceName());
            }
        }
        return new ArrayList<>(v);
    }

    /** B03 리더 선출 컨슈머 그룹 이름 (INTERFACES-v2.2 §4). */
    public static String leaderGroup(String site) {
        return SiteCode.bridgePrincipal(site) + "-leader";
    }

    /** acls.yaml 의 bridge-{site} 항목이 계약(스펙 00 §6.5)의 접속 패키지 토픽과 같은지. 다르면 설명, 같으면 null. */
    public static String bridgeMismatch(AclCatalog catalog) {
        AclCatalog.Principal tpl = catalog.find("bridge-" + AclCatalog.SITE_VAR);
        if (tpl == null) return "acls.yaml 에 bridge-{site} 주체가 없습니다";
        AclCatalog.Principal p = catalog.sitePrincipals(SAMPLE_SITE).stream()
                .filter(x -> x.name().equals("bridge-" + SAMPLE_SITE)).findFirst().orElseThrow();
        ConnectionPackage.TopicSet c = ConnectionPackages.bridgeTopics(SAMPLE_SITE);
        if (!new TreeSet<>(p.write()).equals(new TreeSet<>(c.write()))) return "bridge-{site} write 목록이 계약과 다릅니다: " + p.write();
        if (!new TreeSet<>(p.read()).equals(new TreeSet<>(c.read()))) return "bridge-{site} read 목록이 계약과 다릅니다: " + p.read();
        if (!("bridge-" + SAMPLE_SITE).equals(p.group())) return "bridge-{site} group 이 계약(bridge-{site})과 다릅니다: " + p.group();
        // B03 (INTERFACES-v2.2 §4): 리더 선출 토픽 Describe, 그룹 bridge-{site}-leader
        String leader = KafkaTopics.bridgeLeader(SAMPLE_SITE);
        if (!p.describe().contains(leader)) return "bridge-{site} describe 에 " + leader + " 가 없습니다";
        if (!p.describe().contains(KafkaTopics.birth(SAMPLE_SITE))) return "bridge-{site} describe 에 iiot.device.birth.{site} 가 없습니다 (B03 스탠바이)";
        if (!p.groups().contains(leaderGroup(SAMPLE_SITE))) return "bridge-{site} groups 에 bridge-{site}-leader 가 없습니다: " + p.groups();
        return null;
    }
}

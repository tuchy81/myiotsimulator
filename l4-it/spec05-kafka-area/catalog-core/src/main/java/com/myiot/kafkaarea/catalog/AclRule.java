package com.myiot.kafkaarea.catalog;

import org.apache.kafka.common.acl.AccessControlEntry;
import org.apache.kafka.common.acl.AclBinding;
import org.apache.kafka.common.acl.AclOperation;
import org.apache.kafka.common.acl.AclPermissionType;
import org.apache.kafka.common.resource.PatternType;
import org.apache.kafka.common.resource.ResourcePattern;
import org.apache.kafka.common.resource.ResourceType;

/** ACL 한 줄. principal 은 "User:" 없는 이름 (= 인증서 CN). */
public record AclRule(String principal, String resourceType, String resourceName, String patternType,
                      String operation, String permission, String host) implements Comparable<AclRule> {
    public static final String CLUSTER_NAME = "kafka-cluster";

    public static AclRule allow(String principal, ResourceType type, String name, PatternType pattern, AclOperation op) {
        return new AclRule(principal, type.name(), name, pattern.name(), op.name(), AclPermissionType.ALLOW.name(), "*");
    }

    public static AclRule of(AclBinding b) {
        String p = b.entry().principal();
        return new AclRule(p.startsWith("User:") ? p.substring(5) : p, b.pattern().resourceType().name(), b.pattern().name(),
                b.pattern().patternType().name(), b.entry().operation().name(), b.entry().permissionType().name(), b.entry().host());
    }

    public AclBinding toBinding() {
        return new AclBinding(
                new ResourcePattern(ResourceType.valueOf(resourceType), resourceName, PatternType.valueOf(patternType)),
                new AccessControlEntry("User:" + principal, host, AclOperation.valueOf(operation), AclPermissionType.valueOf(permission)));
    }

    /** 이 규칙이 주어진 토픽 이름에 적용되는지 (LITERAL "*", LITERAL 이름, PREFIXED). */
    public boolean coversTopic(String topic) {
        if (!ResourceType.TOPIC.name().equals(resourceType)) return false;
        if (PatternType.PREFIXED.name().equals(patternType)) return topic.startsWith(resourceName);
        return "*".equals(resourceName) || resourceName.equals(topic);
    }

    /** 이 규칙이 주어진 접두어로 시작하는 토픽 중 하나라도 건드릴 수 있는지. */
    public boolean mayCoverTopicPrefix(String prefix) {
        if (!ResourceType.TOPIC.name().equals(resourceType)) return false;
        if ("*".equals(resourceName)) return true;
        if (PatternType.PREFIXED.name().equals(patternType)) return prefix.startsWith(resourceName) || resourceName.startsWith(prefix);
        return resourceName.startsWith(prefix);
    }

    private String sortKey() {
        return principal + "|" + resourceType + "|" + resourceName + "|" + patternType + "|" + operation + "|" + permission + "|" + host;
    }

    @Override
    public int compareTo(AclRule o) {
        return sortKey().compareTo(o.sortKey());
    }
}

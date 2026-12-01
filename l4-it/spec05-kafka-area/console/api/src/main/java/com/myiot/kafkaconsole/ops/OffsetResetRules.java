package com.myiot.kafkaconsole.ops;

/** 오프셋 재설정의 조건과 영향 계산 (스펙 05 §6.6). 순수 함수만 둔다. */
public final class OffsetResetRules {
    public static final String BRIDGE_PREFIX = "bridge-";

    /** 파티션 하나의 계획. reread = 다시 읽게 될 건수, skipped = 건너뛰는 건수(유실). */
    public record Plan(long committed, long begin, long end, long requested, long target, long reread, long skipped) {}

    private OffsetResetRules() {}

    /**
     * 재설정할 수 없는 이유의 코드. 없으면 null.
     * bridge-* 그룹은 대상이 아니다 (건드리면 명령이 다시 내려가거나 빠진다). 멤버가 있는(서비스가 도는) 그룹도 안 된다.
     */
    public static String problemCode(String groupId, int members) {
        if (groupId == null || groupId.isBlank()) return "GROUP_REQUIRED";
        if (groupId.startsWith(BRIDGE_PREFIX)) return "BRIDGE_GROUP";
        if (members > 0) return "GROUP_ACTIVE";
        return null;
    }

    public static String problemMessage(String code, String groupId, int members) {
        return switch (code) {
            case "BRIDGE_GROUP" -> "bridge-* 그룹의 오프셋은 재설정할 수 없습니다. 명령이 다시 내려가거나 빠집니다: " + groupId;
            case "GROUP_ACTIVE" -> "그룹에 멤버가 " + members + "명 있습니다. 서비스를 정지해 멤버가 0명이 된 뒤에만 재설정할 수 있습니다: " + groupId;
            default -> "컨슈머 그룹을 지정하세요";
        };
    }

    /**
     * 영향 계산. 요청한 위치는 [begin, end] 안으로 맞춘다 (보존 기간이 지나 지워진 구간이나 아직 없는 구간으로는 못 간다).
     * 뒤로 돌리면 committed − target 건을 다시 읽고, 앞으로 건너뛰면 target − committed 건을 처리하지 않는다.
     */
    public static Plan plan(long committed, long begin, long end, long requested) {
        long target = Math.max(begin, Math.min(requested, end));
        // 커밋 위치가 보존 삭제로 begin 보다 앞에 있으면 실제로 읽을 수 있는 것은 begin 부터다
        long from = Math.max(begin, Math.min(committed, end));
        return new Plan(committed, begin, end, requested, target, Math.max(0, from - target), Math.max(0, target - from));
    }
}

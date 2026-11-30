package com.myiot.site.testkit.edgestub;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.payload.TagType;
import java.util.ArrayList;
import java.util.List;

/**
 * 엣지 1대의 모형: 장치 DEV-01…, 태그 t/0001… (스펙 00 §2 식별자 규칙).
 * 태그 타입은 대부분 Float이고 10개마다 Int32·Boolean·String이 하나씩 섞인다.
 * 값은 (태그 번호, tick)의 함수라서 버퍼에는 tick만 남기면 재전송 때 같은 값을 다시 만들 수 있다.
 */
public final class EdgeModel {
    public record Tag(int index, String name, TagType type, String engUnit) {}

    public final String group;
    public final String edgeId;
    public final List<String> devices;
    public final List<Tag> tags;

    public EdgeModel(String group, String edgeId, int deviceCount, int tagCount) {
        this.group = IdRules.requireNodeId(group, "group");
        this.edgeId = IdRules.requireNodeId(edgeId, "edgeNodeId");
        List<String> d = new ArrayList<>();
        for (int i = 1; i <= deviceCount; i++) d.add(String.format("DEV-%02d", i));
        this.devices = List.copyOf(d);
        List<Tag> t = new ArrayList<>();
        for (int i = 1; i <= tagCount; i++) {
            TagType type = switch (i % 10) {
                case 4 -> TagType.INT32;
                case 7 -> TagType.BOOL;
                case 0 -> TagType.STRING;
                default -> TagType.FLOAT;
            };
            String unit = switch (type) {
                case FLOAT -> i % 3 == 0 ? "A" : i % 3 == 1 ? "V" : "C";
                case INT32 -> "count";
                default -> null;
            };
            t.add(new Tag(i - 1, String.format("t/%04d", i), type, unit));
        }
        this.tags = List.copyOf(t);
    }

    /** alias는 엣지 노드 안에서 유일해야 한다 (Sparkplug 3.0). 1부터 시작. */
    public long alias(int device, int tag) {
        return (long) device * tags.size() + tag + 1;
    }

    public static float floatValue(int tag, long tick) {
        return (float) (50.0 + (tag % 17) + 10.0 * Math.sin((tick + tag) / 20.0));
    }

    public static int intValue(int tag, long tick) {
        return (int) ((tick + tag) % 100_000);
    }

    public static boolean boolValue(int tag, long tick) {
        return ((tick / 10) + tag) % 2 == 0;
    }

    public static String stringValue(int tag, long tick) {
        return "S" + ((tick / 30 + tag) % 5);
    }

    public static Object value(Tag t, long tick) {
        return switch (t.type()) {
            case INT32 -> intValue(t.index(), tick);
            case BOOL -> boolValue(t.index(), tick);
            case STRING -> stringValue(t.index(), tick);
            default -> floatValue(t.index(), tick);
        };
    }
}

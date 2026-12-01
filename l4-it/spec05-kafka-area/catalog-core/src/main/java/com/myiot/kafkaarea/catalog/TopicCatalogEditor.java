package com.myiot.kafkaarea.catalog;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * `catalog/topics.yaml` 의 한 줄을 고친다 (주석과 정렬은 그대로 둔다).
 * 파티션 수가 원본보다 많아졌을 때 원본을 실제에 맞추는 데만 쓴다 (스펙 05 §5.1: 줄일 수 없으므로 원본을 고친다).
 */
public final class TopicCatalogEditor {
    private TopicCatalogEditor() {}

    /** 실제 토픽 이름 → 카탈로그 항목 이름 ("iiot.raw.HHI-D01-P03" → "iiot.raw.{site}"). 카탈로그에 없으면 null. */
    public static String entryNameOf(TopicCatalog catalog, String topic) {
        for (TopicCatalog.TopicDef d : catalog.shared()) if (d.name().equals(topic)) return d.name();
        for (TopicCatalog.TopicDef d : catalog.perSite()) {
            String prefix = d.name().substring(0, d.name().length() - TopicCatalog.SITE_VAR.length());
            if (topic.startsWith(prefix) && topic.length() > prefix.length()) return d.name();
        }
        return null;
    }

    public static int partitionsOf(TopicCatalog catalog, String entryName) {
        return java.util.stream.Stream.concat(catalog.shared().stream(), catalog.perSite().stream())
                .filter(d -> d.name().equals(entryName)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("카탈로그에 없는 항목: " + entryName)).partitions();
    }

    /** entryName 항목의 partitions 값을 바꾼 새 YAML. 결과는 다시 해석해 검증한다. 늘리는 것만 된다. */
    public static String setPartitions(String yaml, String entryName, int partitions) {
        TopicCatalog before = TopicCatalog.parse(yaml);
        int old = partitionsOf(before, entryName);
        if (partitions <= old) throw new IllegalArgumentException("원본의 파티션 수는 늘릴 수만 있습니다 (" + entryName + ": " + old + " → " + partitions + ")");
        Pattern line = Pattern.compile("(name:\\s*\"?" + Pattern.quote(entryName) + "\"?\\s*,[^\\n]*?partitions:\\s*)(\\d+)(\\s*)");
        Matcher m = line.matcher(yaml);
        if (!m.find()) throw new IllegalArgumentException("topics.yaml 에서 '" + entryName + "' 줄을 찾지 못했습니다 (한 줄 표기만 고칠 수 있습니다)");
        String digits = String.valueOf(partitions);
        // 자릿수가 늘면 뒤의 정렬용 공백을 그만큼 줄인다
        String pad = m.group(3);
        int shrink = Math.min(Math.max(0, digits.length() - m.group(2).length()), Math.max(0, pad.length() - 1));
        String out = yaml.substring(0, m.start()) + m.group(1) + digits + pad.substring(shrink) + yaml.substring(m.end());
        if (partitionsOf(TopicCatalog.parse(out), entryName) != partitions) throw new IllegalStateException("topics.yaml 수정 검증 실패: " + entryName);
        return out;
    }
}

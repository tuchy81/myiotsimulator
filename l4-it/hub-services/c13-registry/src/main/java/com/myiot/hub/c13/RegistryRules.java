package com.myiot.hub.c13;

import com.myiot.contracts.IdRules;
import com.myiot.hub.c13.Model.AasBinding;
import com.myiot.hub.c13.Model.AssetNode;
import com.myiot.hub.c13.Model.MetricBinding;
import com.myiot.hub.c13.Model.StdMetric;
import com.myiot.hub.c13.Model.UnsPolicy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/** C13 입력 검사 (아키텍처 §4.2 형식 규칙, B09). 위반이면 사유 목록, 통과면 빈 목록. */
public final class RegistryRules {
    public static final Pattern ASSET_ID = Pattern.compile("^AST-[0-9]{6}$");
    public static final Pattern SEGMENT = Pattern.compile("^[a-z0-9][a-z0-9-]{0,63}$");
    public static final Pattern METRIC_ID = Pattern.compile("^[A-Z][A-Z0-9_]{1,63}$");
    public static final Pattern NODE_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9/_.-]{0,63}$");
    public static final Set<String> DATA_TYPES = Set.of("Double", "Int64", "Boolean", "String");
    public static final Set<String> UNS_KINDS = Set.of("STATE", "EVENT");
    public static final String[] LEVEL_NAMES = {"", "기업", "사이트", "구역", "라인", "자산"};

    private RegistryRules() {}

    public static List<String> asset(AssetNode a, Function<String, AssetNode> find) {
        List<String> e = new ArrayList<>();
        if (a.id() == null || !NODE_ID.matcher(a.id()).matches()) e.add("id 형식이 틀립니다: " + a.id());
        if (a.level() < 1 || a.level() > 5) e.add("level 은 1–5 (기업·사이트·구역·라인·자산): " + a.level());
        if (a.name() == null || a.name().isBlank()) e.add("name 이 없습니다");
        if (a.segment() == null || !SEGMENT.matcher(a.segment()).matches()) e.add("segment 는 소문자·숫자·- 만: " + a.segment());
        if (a.level() == 5 && (a.id() == null || !ASSET_ID.matcher(a.id()).matches())) e.add("5단(자산)의 id 는 AST-6자리: " + a.id());
        if (a.level() != 5 && a.id() != null && ASSET_ID.matcher(a.id()).matches()) e.add("AST- id 는 5단(자산)에만 씁니다: " + a.id());
        if (a.level() == 1) {
            if (a.parentId() != null) e.add("1단(기업)에는 parentId 가 없습니다");
        } else if (a.level() > 1 && a.level() <= 5) {
            AssetNode p = a.parentId() == null ? null : find.apply(a.parentId());
            if (p == null) e.add("parentId 가 없거나 모르는 노드입니다: " + a.parentId());
            else if (p.level() != a.level() - 1) e.add("부모의 level 은 " + (a.level() - 1) + " 이어야 합니다 (부모 " + p.id() + " = " + p.level() + ")");
        }
        return e;
    }

    public static List<String> metric(StdMetric m) {
        List<String> e = new ArrayList<>();
        if (m.metricId() == null || !METRIC_ID.matcher(m.metricId()).matches()) e.add("metricId 형식이 틀립니다 (대문자·숫자·_): " + m.metricId());
        if (m.name() == null || m.name().isBlank()) e.add("name 이 없습니다");
        if (m.dataType() == null || !DATA_TYPES.contains(m.dataType())) e.add("dataType 은 " + DATA_TYPES + " 중 하나: " + m.dataType());
        if (m.segment() == null || !SEGMENT.matcher(m.segment()).matches()) e.add("segment 는 소문자·숫자·- 만: " + m.segment());
        return e;
    }

    /**
     * 바인딩 검사. 같은 원천(사이트·엣지·장치·태그)과 같은 자산 키(asset_id + metric_id)에서 유효기간이 겹치면 안 된다
     * (C09 가 ts 시점에 바인딩 하나를 고를 수 있어야 한다).
     */
    public static List<String> binding(MetricBinding b, Function<String, AssetNode> asset, Function<String, StdMetric> metric,
                                       Collection<MetricBinding> others) {
        List<String> e = new ArrayList<>();
        try {
            IdRules.requireNodeId(b.site(), "site");
            IdRules.requireNodeId(b.edgeNodeId(), "edgeNodeId");
            IdRules.requireNodeId(b.deviceId(), "deviceId");
        } catch (IllegalArgumentException x) {
            e.add(x.getMessage());
        }
        if (b.sourceMetric() == null || b.sourceMetric().isBlank()) e.add("sourceMetric 이 없습니다");
        AssetNode a = b.assetId() == null ? null : asset.apply(b.assetId());
        if (a == null) e.add("모르는 자산입니다: " + b.assetId());
        else if (a.level() != 5) e.add("바인딩은 5단(자산) 노드에만: " + b.assetId());
        if (b.metricId() == null || metric.apply(b.metricId()) == null) e.add("모르는 표준 메트릭입니다: " + b.metricId());
        if (b.validFrom() < 0) e.add("validFrom 은 0 이상");
        if (b.validTo() != null && b.validTo() <= b.validFrom()) e.add("validTo 는 validFrom 보다 커야 합니다");
        if (!e.isEmpty()) return e;
        for (MetricBinding o : others) {
            if (b.id() != null && b.id().equals(o.id())) continue;
            if (!b.overlaps(o)) continue;
            if (b.sameSource(o)) e.add("같은 원천의 바인딩 #" + o.id() + " 과 유효기간이 겹칩니다");
            else if (b.assetId().equals(o.assetId()) && b.metricId().equals(o.metricId()))
                e.add("같은 자산 키(" + b.assetId() + "/" + b.metricId() + ")의 바인딩 #" + o.id() + " 과 유효기간이 겹칩니다");
        }
        return e;
    }

    public static List<String> unsPolicy(UnsPolicy p, Function<String, StdMetric> metric) {
        List<String> e = new ArrayList<>();
        if (metric.apply(p.metricId()) == null) e.add("모르는 표준 메트릭입니다: " + p.metricId());
        if (p.kind() == null || !UNS_KINDS.contains(p.kind())) e.add("kind 는 STATE | EVENT: " + p.kind());
        if (p.republishSec() != null && p.republishSec() <= 0) e.add("republishSec 는 양수");
        if (p.expireSec() != null && p.expireSec() <= 0) e.add("expireSec 는 양수");
        return e;
    }

    public static List<String> aas(AasBinding b, Function<String, AssetNode> asset, Function<String, StdMetric> metric) {
        List<String> e = new ArrayList<>();
        AssetNode a = b.assetId() == null ? null : asset.apply(b.assetId());
        if (a == null || a.level() != 5) e.add("5단(자산) 노드가 아닙니다: " + b.assetId());
        if (b.metricId() == null || metric.apply(b.metricId()) == null) e.add("모르는 표준 메트릭입니다: " + b.metricId());
        if (b.shellId() == null || b.shellId().isBlank()) e.add("shellId 가 없습니다");
        if (b.submodelIdShort() == null || b.submodelIdShort().isBlank()) e.add("submodelIdShort 가 없습니다");
        if (b.idShort() == null || !b.idShort().matches("^[A-Za-z][A-Za-z0-9_]*$")) e.add("idShort 형식이 틀립니다: " + b.idShort());
        return e;
    }

    /** UNS 경로 = 자산 노드 5단의 segment + 메트릭 segment (아키텍처 §8.5 {기업}/{사이트}/{구역}/{라인}/{자산}/{메트릭}). */
    public static String unsPath(String assetId, StdMetric m, Function<String, AssetNode> find) {
        List<String> parts = new ArrayList<>();
        AssetNode n = find.apply(assetId);
        int guard = 0;
        while (n != null && guard++ < 6) {
            parts.add(0, n.segment());
            n = n.parentId() == null ? null : find.apply(n.parentId());
        }
        if (parts.size() != 5 || m == null) return null;
        return String.join("/", parts) + "/" + m.segment();
    }
}

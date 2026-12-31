package com.myiot.hub.c13;

import com.myiot.contracts.Yaml;
import com.myiot.hub.c13.Model.AasBinding;
import com.myiot.hub.c13.Model.AssetNode;
import com.myiot.hub.c13.Model.MetricBinding;
import com.myiot.hub.c13.Model.StdMetric;
import com.myiot.hub.c13.Model.UnsPolicy;
import java.util.ArrayList;
import java.util.List;

/**
 * 초기 데이터: 허브 stub 의 정적 바인딩 파일(l4-it/hub-stubs/config/bindings.yaml)을 C13 테이블로 옮긴다 (B09 "stub 의 bindings.yaml 은
 * C13 초기 데이터로 쓴다"). UNS 경로 앞 5조각이 자산 노드 5단, 마지막 조각이 표준 메트릭의 segment 가 된다.
 * 바인딩이 하나도 없을 때만 한 번 넣는다 (멱등). 유효기간은 0부터 열림.
 */
public final class SeedImporter {
    public record SeedBinding(String site, String edgeNodeId, String deviceId, String tag, String assetId, String metricId, String unit,
                              String unsPath, String aasIdShort) {}

    public record SeedFile(List<SeedBinding> bindings) {}

    public static final String AAS_SUBMODEL = "OperationalData";

    private SeedImporter() {}

    /** @return 넣은 바인딩 수와 건너뛴 사유 */
    public static Result importYaml(String yaml, RegistryService svc, String actor) {
        SeedFile f = Yaml.read(yaml, SeedFile.class);
        List<String> skipped = new ArrayList<>();
        int n = 0;
        if (f.bindings() == null) return new Result(0, skipped);
        for (SeedBinding b : f.bindings()) {
            String[] p = b.unsPath() == null ? new String[0] : b.unsPath().split("/");
            if (p.length != 6) {
                skipped.add(b.tag() + ": unsPath 는 6조각({기업}/{사이트}/{구역}/{라인}/{자산}/{메트릭})이어야 합니다: " + b.unsPath());
                continue;
            }
            String parent = null;
            StringBuilder path = new StringBuilder();
            for (int level = 1; level <= 5; level++) {
                String seg = p[level - 1];
                if (path.length() > 0) path.append('/');
                path.append(seg);
                String id = level == 5 ? b.assetId() : path.toString();
                if (svc.store().asset(id) == null) svc.saveAsset(new AssetNode(id, parent, level, seg, seg), actor);
                parent = id;
            }
            if (svc.store().metric(b.metricId()) == null) {
                svc.saveMetric(new StdMetric(b.metricId(), b.metricId(), b.unit(), "Double", p[5], "bindings.yaml 에서 옮김"), actor);
                svc.saveUnsPolicy(new UnsPolicy(b.metricId(), "STATE", true, 600, 1800), actor);
            }
            svc.saveBinding(new MetricBinding(null, b.site(), b.edgeNodeId(), b.deviceId(), b.tag(), b.assetId(), b.metricId(), b.unit(), 0, null),
                    actor);
            if (b.aasIdShort() != null) {
                svc.saveAas(new AasBinding(b.assetId(), b.metricId(), "urn:hhi:aas:" + b.assetId(), AAS_SUBMODEL, b.aasIdShort(), null), actor);
            }
            n++;
        }
        return new Result(n, skipped);
    }

    public record Result(int imported, List<String> skipped) {}
}

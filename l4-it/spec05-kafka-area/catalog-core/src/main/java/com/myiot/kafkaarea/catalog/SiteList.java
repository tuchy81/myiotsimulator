package com.myiot.kafkaarea.catalog;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.Yaml;
import java.util.ArrayList;
import java.util.List;

/**
 * 카탈로그의 사이트 목록 `catalog/sites.yaml` (스펙 05 §5.1, §6.3). 토픽 카탈로그의 perSite 항목과 bridge-{site} 계정을
 * 어느 사이트에 펼칠지 정하는 원본이다. 콘솔이 온보딩·중지·재개·폐기 때 이 파일을 먼저 고치고 그다음 클러스터에 적용한다.
 */
public record SiteList(List<Site> sites) {
    public static final String ACTIVE = "active", STOPPED = "stopped";

    public record Site(String code, String status) {
        public Site {
            IdRules.requireNodeId(code, "site");
            status = status == null || status.isBlank() ? ACTIVE : status;
            if (!ACTIVE.equals(status) && !STOPPED.equals(status)) throw new IllegalArgumentException("sites.yaml: status 는 active|stopped: " + status);
        }
    }

    public SiteList {
        sites = sites == null ? List.of() : List.copyOf(sites);
        if (sites.stream().map(Site::code).distinct().count() != sites.size()) throw new IllegalArgumentException("sites.yaml: 사이트 코드가 겹칩니다");
    }

    public static SiteList parse(String yaml) {
        if (yaml == null || yaml.isBlank()) return new SiteList(List.of());
        SiteList l = Yaml.read(yaml, SiteList.class);
        return l == null ? new SiteList(List.of()) : l;
    }

    public List<String> codes() {
        return sites.stream().map(Site::code).sorted().toList();
    }

    public List<String> activeCodes() {
        return sites.stream().filter(s -> ACTIVE.equals(s.status())).map(Site::code).sorted().toList();
    }

    public Site find(String code) {
        return sites.stream().filter(s -> s.code().equals(code)).findFirst().orElse(null);
    }

    /** 사이트를 넣거나 상태를 바꾼 새 목록. */
    public SiteList with(String code, String status) {
        List<Site> l = new ArrayList<>(sites.stream().filter(s -> !s.code().equals(code)).toList());
        l.add(new Site(code, status));
        l.sort(java.util.Comparator.comparing(Site::code));
        return new SiteList(l);
    }

    public SiteList without(String code) {
        return new SiteList(sites.stream().filter(s -> !s.code().equals(code)).toList());
    }

    public String toYaml() {
        StringBuilder sb = new StringBuilder("""
                # 카탈로그의 사이트 목록 (스펙 05 §5.1, §6.3). Kafka 콘솔이 관리한다: 온보딩·중지·재개·폐기 때 이 파일을 먼저 고치고
                # 그다음 클러스터에 적용한다. 손으로 고쳤다면 콘솔의 '카탈로그 다시 읽기' 뒤 차이를 적용한다.
                """);
        if (sites.isEmpty()) return sb.append("sites: []\n").toString();
        sb.append("sites:\n");
        for (Site s : sites) sb.append("  - { code: ").append(s.code()).append(", status: ").append(s.status()).append(" }\n");
        return sb.toString();
    }
}

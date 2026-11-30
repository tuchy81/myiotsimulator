package com.myiot.kafkaarea.catalog;

import com.myiot.contracts.IdRules;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 사이트 코드 형식 검사 (스펙 05 §6.3-1, 스펙 00 §2): {법인}-{사업부코드}-{위치코드}, 예 HHI-D01-P03. */
public final class SiteCode {
    public static final Pattern FORMAT = Pattern.compile("^([A-Z][A-Z0-9]{1,7})-([A-Z][0-9]{2})-([A-Z][0-9]{2,3})$");

    private SiteCode() {}

    /** 문제가 있으면 한국어 설명, 없으면 null. division 이 null 이면 사업부 일치는 검사하지 않는다. */
    public static String problem(String site, String division) {
        if (site == null || site.isBlank()) return "사이트 코드를 넣으세요";
        if (!IdRules.isNodeId(site)) return "사이트 코드는 영문 대문자, 숫자, '-' 만 쓸 수 있고 32자 이내입니다: " + site;
        Matcher m = FORMAT.matcher(site);
        if (!m.matches()) return "사이트 코드 형식은 {법인}-{사업부코드}-{위치코드} 입니다 (예: HHI-D01-P03): " + site;
        if (division != null && !division.isBlank() && !division.equals(m.group(2))) {
            return "이 Kafka 영역은 사업부 " + division + " 용입니다. 사이트의 사업부 코드가 다릅니다: " + m.group(2);
        }
        return null;
    }

    public static void require(String site, String division) {
        String p = problem(site, division);
        if (p != null) throw new IllegalArgumentException(p);
    }

    public static String bridgePrincipal(String site) {
        return "bridge-" + IdRules.requireNodeId(site, "site");
    }
}

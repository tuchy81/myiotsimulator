package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Yaml;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * site.yaml(스펙 04 §3.2)과 브로커 설정 템플릿. 설치 스크립트(install/iiot-site)와 같은 템플릿·같은 치환 규칙을 쓴다:
 * {@code {{키}}} 또는 {@code {{키|기본값}}}, 키는 site.yaml의 점 경로(예: broker.bridgeQueueLen).
 */
@Component
public class SiteConfig {
    private static final Pattern VAR = Pattern.compile("\\{\\{([A-Za-z0-9_.]+)(?:\\|([^}]*))?}}");
    static final String EXT_MARKER = "%% {{EXT_VIRTUAL_EDGE_RULES}}";

    private final ConsoleProperties props;
    private final Db db;

    public SiteConfig(ConsoleProperties props, Db db) {
        this.props = props;
        this.db = db;
    }

    /** site.yaml을 점 경로 → 값으로 편다. 파일이 없으면 site만 있는 빈 설정. 콘솔에서 바꾼 한도(setting)가 우선한다. */
    public Map<String, String> values() {
        Map<String, String> m = new LinkedHashMap<>();
        Path f = Path.of(props.siteFile());
        if (Files.isReadable(f)) {
            try {
                flatten("", Yaml.MAPPER.readTree(Files.readString(f)), m);
            } catch (Exception e) {
                throw new IllegalStateException("site.yaml unreadable: " + e.getMessage());
            }
        }
        m.put("site", props.site());
        for (String k : List.of("broker.edgeMessagesRate", "broker.edgeMaxConnRate")) {
            String v = db.setting(k, null);
            if (v != null) m.put(k, v);
        }
        return m;
    }

    public String value(String key, String def) {
        return values().getOrDefault(key, def);
    }

    private static void flatten(String prefix, JsonNode n, Map<String, String> out) {
        if (n == null || n.isNull()) return;
        if (n.isObject()) n.fields().forEachRemaining(e -> flatten(prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey(), e.getValue(), out));
        else if (n.isValueNode()) out.put(prefix, n.asText());
    }

    public static String render(String template, Map<String, String> values) {
        Matcher m = VAR.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String v = values.get(m.group(1));
            if (v == null) v = m.group(2);
            if (v == null) throw new IllegalStateException("site.yaml value missing: " + m.group(1));
            m.appendReplacement(sb, Matcher.quoteReplacement(v));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 현재 site.yaml과 등록된 예외 소스로 ACL을 만든다 (스펙 04 §4.2). */
    public String renderAcl(List<String> virtualEdges) {
        try {
            String tmpl = Files.readString(Path.of(props.templatesDir(), "acl.conf.tmpl"));
            return renderAcl(tmpl, values(), virtualEdges);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("acl template unreadable: " + e.getMessage());
        }
    }

    static String renderAcl(String tmpl, Map<String, String> values, List<String> virtualEdges) {
        String site = values.get("site");
        StringBuilder rules = new StringBuilder();
        for (String ve : virtualEdges) {
            rules.append("{allow, {username, \"ext-adapter-").append(site).append("\"}, publish, [\"spBv1.0/").append(site).append("/+/").append(ve)
                    .append("\", \"spBv1.0/").append(site).append("/+/").append(ve).append("/#\"]}.\n");
            rules.append("{allow, {username, \"ext-adapter-").append(site).append("\"}, subscribe, [\"spBv1.0/").append(site).append("/NCMD/").append(ve).append("\"]}.\n");
        }
        return render(tmpl.replace(EXT_MARKER, rules.toString().stripTrailing()), values);
    }
}

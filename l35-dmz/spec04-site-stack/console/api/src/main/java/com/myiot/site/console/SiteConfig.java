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
 * <p>
 * 브로커 설정의 원본은 site.yaml이다 (스펙 04 §4.4). "원본이 기대하는 설정"은 한 곳에서만 나온다:
 * templates/emqx.conf.tmpl·acl.conf.tmpl 을 site.yaml 값으로 채운 결과다. 설치(render.py)는 그 결과를 파일로 놓고,
 * 콘솔은 같은 결과를 읽어({@link #expected()}) 적용·비교·되돌리기에 쓴다. 설정 값과 기본값을 코드에 따로 적지 않는다.
 * 콘솔에서 바꾼 한도는 site.yaml에 먼저 쓴다({@link #update}). 콘솔 DB에 덮어쓸 값을 두던 v1.0 방식은 없앴다.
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

    /** site.yaml을 점 경로 → 값으로 편다. 파일이 없으면 site만 있는 빈 설정. */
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
        return m;
    }

    public String path() {
        return props.siteFile();
    }

    /** emqx.conf 템플릿을 지금의 site.yaml로 채운 글자. */
    public String renderEmqx() {
        try {
            return render(Files.readString(Path.of(props.templatesDir(), "emqx.conf.tmpl")), values());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("emqx.conf template unreadable: " + e.getMessage());
        }
    }

    /** 원본이 기대하는 브로커 설정 (채운 emqx.conf를 읽은 것). 적용·비교·되돌리기가 모두 이것을 쓴다. */
    public Map<String, Object> expected() {
        return Hocon.parse(renderEmqx());
    }

    /** 등록된 예외 소스의 가상 엣지 (ACL에 규칙이 들어간다). */
    public List<String> virtualEdges() {
        return db.rows("select virtual_edge from ext_source where enabled order by virtual_edge").stream().map(r -> (String) r.get("virtualEdge")).toList();
    }

    /** 원본이 기대하는 ACL. */
    public String acl() {
        return renderAcl(virtualEdges());
    }

    /**
     * site.yaml의 값을 바꿔 쓴다 (스펙 04 §4.4 MUST: 원본을 먼저 고친다). 주석과 나머지 줄은 그대로 둔다.
     * 쓸 수 없으면 IllegalStateException — 그러면 호출한 쪽은 브로커를 건드리지 않는다.
     * @return 바뀌기 전 값 (없던 키는 null)
     */
    public synchronized Map<String, String> update(Map<String, String> changes) {
        Path f = Path.of(props.siteFile());
        try {
            String text = Files.readString(f);
            Map<String, String> before = new LinkedHashMap<>();
            Map<String, String> now = new LinkedHashMap<>();
            flatten("", Yaml.MAPPER.readTree(text), now);
            for (Map.Entry<String, String> c : changes.entrySet()) {
                before.put(c.getKey(), now.get(c.getKey()));
                text = setYaml(text, c.getKey(), c.getValue());
            }
            // 쓰기 전에 다시 읽어 본다: 깨진 YAML을 원본으로 남기지 않는다
            Map<String, String> check = new LinkedHashMap<>();
            flatten("", Yaml.MAPPER.readTree(text), check);
            for (Map.Entry<String, String> c : changes.entrySet()) {
                if (!c.getValue().equals(check.get(c.getKey()))) throw new IllegalStateException("site.yaml 편집 결과가 맞지 않습니다: " + c.getKey());
            }
            // 파일 하나만 마운트된 경우가 있어 이름 바꾸기가 아니라 제자리에 쓴다
            Files.writeString(f, text);
            return before;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("site.yaml(" + f + ")에 쓸 수 없습니다: " + e + " — 원본을 고치지 못해 브로커에도 적용하지 않았습니다");
        }
    }

    private static final Pattern TOP = Pattern.compile("^([A-Za-z0-9_]+):.*$");

    /**
     * "섹션.키" 한 줄을 고친다 (두 단계 키만). 값은 숫자가 아니면 큰따옴표로 감싼다. 줄 끝 주석은 남긴다.
     * 키가 없으면 섹션 맨 앞에, 섹션이 없으면 파일 끝에 더한다.
     */
    static String setYaml(String text, String dotted, String value) {
        String[] k = dotted.split("\\.");
        if (k.length != 2) throw new IllegalArgumentException("두 단계 키만 고칠 수 있습니다: " + dotted);
        String rendered = value.matches("-?\\d+") ? value : "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        String[] lines = text.split("\n", -1);
        int section = -1;
        Pattern key = Pattern.compile("^(\\s+)" + Pattern.quote(k[1]) + ":\\s*(\"[^\"]*\"|'[^']*'|[^#]*?)(\\s+#.*)?$");
        for (int i = 0; i < lines.length; i++) {
            Matcher top = TOP.matcher(lines[i]);
            if (top.matches()) {
                if (section >= 0) break;
                if (top.group(1).equals(k[0])) section = i;
                continue;
            }
            if (section < 0) continue;
            Matcher m = key.matcher(lines[i]);
            // 섹션 바로 아래 단계(들여쓰기가 가장 얕은 줄)만 본다
            if (m.matches() && m.group(1).length() == indentOf(lines, section)) {
                lines[i] = m.group(1) + k[1] + ": " + rendered + (m.group(3) == null ? "" : m.group(3));
                return String.join("\n", lines);
            }
        }
        List<String> out = new java.util.ArrayList<>(List.of(lines));
        if (section < 0) {
            while (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) out.remove(out.size() - 1);
            out.add(k[0] + ":");
            out.add("  " + k[1] + ": " + rendered);
            out.add("");
        } else {
            int ind = indentOf(lines, section);
            out.add(section + 1, " ".repeat(ind <= 0 ? 2 : ind) + k[1] + ": " + rendered);
        }
        return String.join("\n", out);
    }

    /** 섹션의 첫 자식 줄의 들여쓰기. 자식이 없으면 -1. */
    private static int indentOf(String[] lines, int section) {
        for (int i = section + 1; i < lines.length; i++) {
            String l = lines[i];
            if (l.isBlank() || l.stripLeading().startsWith("#")) continue;
            int ind = l.length() - l.stripLeading().length();
            return ind == 0 ? -1 : ind;
        }
        return -1;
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

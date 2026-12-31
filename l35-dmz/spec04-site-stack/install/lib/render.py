#!/usr/bin/env python3
"""site.yaml(스펙 04 §3.2)에서 EMQX 설정과 compose 환경 파일을 만든다.

원본과 생성기 (스펙 04 §4.4): 브로커 설정의 내용은 templates/*.tmpl 에만 있다. 이 스크립트(설치 시점)와 콘솔(SiteConfig.java, 실행 중
적용·어긋남 검사)은 둘 다 그 템플릿의 {{키|기본값}} 자리를 site.yaml 값으로 채울 뿐이고, 설정 값이나 기본값을 따로 갖지 않는다.

치환 규칙은 콘솔(SiteConfig.java)과 같다: {{키}} 또는 {{키|기본값}}, 키는 site.yaml의 점 경로.
PyYAML이 없으면 site.yaml이 쓰는 범위(들여쓰기 맵, 한 줄 { } 맵, 스칼라)만 읽는 작은 파서를 쓴다.
사용: render.py <site.yaml> <templates 디렉터리> <출력 디렉터리> [KEY=VALUE ...]   (뒤의 KEY=VALUE는 .env에 덧붙인다)
"""
import os
import re
import sys


def scalar(v):
    v = v.strip()
    if len(v) >= 2 and v[0] == v[-1] and v[0] in "\"'":
        return v[1:-1]
    return v


def strip_comment(line):
    out, quote = [], None
    for i, ch in enumerate(line):
        if quote:
            if ch == quote:
                quote = None
        elif ch in "\"'":
            quote = ch
        elif ch == "#" and (i == 0 or line[i - 1] in " \t"):
            break
        out.append(ch)
    return "".join(out).rstrip()


def mini_yaml(text):
    root, stack = {}, [(-1, None)]
    stack[0] = (-1, root)
    for raw in text.splitlines():
        line = strip_comment(raw)
        if not line.strip():
            continue
        indent = len(line) - len(line.lstrip())
        key, _, val = line.strip().partition(":")
        val = val.strip()
        while stack and indent <= stack[-1][0]:
            stack.pop()
        parent = stack[-1][1]
        if val == "":
            child = {}
            parent[key] = child
            stack.append((indent, child))
        elif val.startswith("{") and val.endswith("}"):
            child = {}
            for part in val[1:-1].split(","):
                if part.strip():
                    k, _, v = part.partition(":")
                    child[k.strip()] = scalar(v)
            parent[key] = child
        else:
            parent[key] = scalar(val)
    return root


def load(path):
    text = open(path, encoding="utf-8").read()
    try:
        import yaml  # type: ignore
        return yaml.safe_load(text)
    except ImportError:
        return mini_yaml(text)


def flatten(prefix, node, out):
    if isinstance(node, dict):
        for k, v in node.items():
            flatten(f"{prefix}.{k}" if prefix else str(k), v, out)
    elif node is not None:
        out[prefix] = str(node).lower() if isinstance(node, bool) else str(node)


VAR = re.compile(r"\{\{([A-Za-z0-9_.]+)(?:\|([^}]*))?\}\}")


def render(template, values):
    def sub(m):
        v = values.get(m.group(1), m.group(2))
        if v is None:
            sys.exit(f"site.yaml value missing: {m.group(1)}")
        return v
    return VAR.sub(sub, template)


def main():
    site_file, tmpl_dir, out_dir = sys.argv[1:4]
    extra = dict(a.split("=", 1) for a in sys.argv[4:])
    cfg = load(site_file)
    if cfg.get("kind") != "SiteConfig" or cfg.get("apiVersion") != "iiot/v1":
        sys.exit("site.yaml: apiVersion iiot/v1, kind SiteConfig 이어야 합니다")
    v = {}
    flatten("", cfg, v)
    site = v.get("site", "")
    if not re.fullmatch(r"[A-Z0-9-]{1,32}", site):
        sys.exit(f"site.yaml: site 형식이 틀립니다: {site}")
    if v.get("bridge.hostId", f"bridge-{site}") != f"bridge-{site}":
        sys.exit(f"site.yaml: bridge.hostId는 bridge-{site} 이어야 합니다 (스펙 00 §2)")
    # B03 브리지 이중화: instances 1(single) | 2(bridge + bridge-b, Kafka 컨슈머 그룹 리더 선출)
    instances = v.get("bridge.instances", "1")
    if instances not in ("1", "2"):
        sys.exit("site.yaml: bridge.instances는 1 또는 2")
    ha_mode = v.get("bridge.haMode", "kafka" if instances == "2" else "single")
    if ha_mode not in ("single", "kafka"):
        sys.exit("site.yaml: bridge.haMode는 single 또는 kafka (k8s Lease는 Helm 설치 범위)")
    if instances == "2" and ha_mode != "kafka":
        sys.exit("site.yaml: bridge.instances: 2 는 bridge.haMode: kafka 가 필요합니다 (이중 액티브 방지)")
    mode = v.get("ra.mode", "pki")
    if mode not in ("pki", "dev"):
        sys.exit("site.yaml: ra.mode는 pki 또는 dev")
    if mode == "dev" and extra.get("IIOT_INSTALL_PROFILE") != "dev":
        sys.exit("site.yaml: ra.mode: dev 는 개발 설치(--dev)에서만 쓸 수 있습니다 (스펙 04 §6)")
    os.makedirs(out_dir, exist_ok=True)
    emqx = render(open(os.path.join(tmpl_dir, "emqx.conf.tmpl"), encoding="utf-8").read(), v)
    acl = open(os.path.join(tmpl_dir, "acl.conf.tmpl"), encoding="utf-8").read()
    # 가상 엣지 규칙은 콘솔이 예외 소스를 등록할 때 채운다. 설치 시점에는 비운다.
    acl = render(acl.replace("%% {{EXT_VIRTUAL_EDGE_RULES}}", "%% (가상 엣지 규칙 없음 — 콘솔 D9에서 소스를 등록하면 채워진다)"), v)
    open(os.path.join(out_dir, "emqx.conf"), "w", encoding="utf-8").write(emqx)
    open(os.path.join(out_dir, "acl.conf"), "w", encoding="utf-8").write(acl)
    # site.yaml은 복사하지 않는다: 콘솔이 받은 그 파일을 원본으로 읽고 쓴다 (스펙 04 §4.4, IIOT_SITE_FILE)
    stale = os.path.join(out_dir, "site.yaml")
    if os.path.exists(stale):
        os.remove(stale)
    env = {
        "SITE": site,
        "DNS_BROKER": v.get("dns.broker", "mqtt.p03.local"),
        "DNS_RA": v.get("dns.ra", "est.p03.local"),
        "DNS_REGISTRY": v.get("dns.registry", "harbor.p03.local"),
        "DNS_CONSOLE": v.get("dns.console", "site-console.p03.local"),
        "RA_MODE": mode,
        "PKI_URL": v.get("ra.pkiUrl", "https://pki.hd.local/api"),
        "TOKEN_TTL_HOURS": v.get("ra.tokenTtlHours", "24"),
        "KAFKA_OFFLINE_AFTER_MS": v.get("bridge.kafkaOfflineAfterMs", "5000"),
        "BRIDGE_INSTANCES": instances,
        "BRIDGE_HA_MODE": ha_mode,
        "REGISTRY_UPSTREAM": v.get("registry.upstream", "harbor.hd.local"),
        "EXT_ENABLED": v.get("ext.enabled", "false"),
    }
    env.update(extra)
    with open(os.path.join(out_dir, ".env"), "w", encoding="utf-8") as f:
        for k, val in env.items():
            f.write(f"{k}={val}\n")
    print(v.get("bridge.kafka.packageFile", ""))


if __name__ == "__main__":
    main()

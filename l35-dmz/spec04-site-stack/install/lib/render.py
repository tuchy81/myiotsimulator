#!/usr/bin/env python3
"""site.yaml(스펙 04 §3.2)에서 EMQX 설정과 compose 환경 파일을 만든다.

원본과 생성기 (스펙 04 §4.4): 브로커 설정의 내용은 templates/*.tmpl 에만 있다. 이 스크립트(설치 시점)와 콘솔(SiteConfig.java, 실행 중
적용·어긋남 검사)은 둘 다 그 템플릿의 {{키|기본값}} 자리를 site.yaml 값으로 채울 뿐이고, 설정 값이나 기본값을 따로 갖지 않는다.

치환 규칙은 콘솔(SiteConfig.java)과 같다: {{키}} 또는 {{키|기본값}}, 키는 site.yaml의 점 경로.
PyYAML이 없으면 site.yaml이 쓰는 범위(들여쓰기 맵, 한 줄 { } 맵, 스칼라)만 읽는 작은 파서를 쓴다.
사용: render.py <site.yaml> <templates 디렉터리> <출력 디렉터리> [KEY=VALUE ...]   (뒤의 KEY=VALUE는 .env에 덧붙인다)

운영 설치 거부 규칙 (점검 A-04, AUDIT-2026-12-31 §5.3): IIOT_INSTALL_PROFILE=dev 가 아니면(= --dev 없이 실행)
  - 비밀값(SECRET_KEYS)은 site.yaml의 secretsFile(권한 0600, KEY=VALUE) 또는 환경변수로 받는다. 없거나 개발 기본값이면 거부
  - 콘솔 사용자(CONSOLE_USERS)는 secretsFile에 해시({bcrypt}…)로 준다. 평문·개발 계정은 거부
  - ra.mode: dev, --stubs(IIOT_STUBS=1)는 거부
거부할 때는 사유를 항목별로 stderr에 쓰고 종료 코드 2로 끝낸다. 아무 파일도 만들지 않는다.
"""
import os
import re
import stat
import sys

# 운영 설치에서 꼭 받아야 하는 비밀값: 키 → (설명, 개발 기본값). 개발 설치(--dev)는 환경변수가 없으면 개발 기본값을 쓴다.
SECRET_KEYS = {
    "EMQX_DASHBOARD_PASSWORD": ("EMQX 대시보드 admin 비밀번호", "dev-emqx-admin"),
    "EMQX_API_SECRET": ("콘솔이 쓰는 EMQX 관리 API Key의 secret", "dev-emqx-secret"),
    "CONSOLE_DB_PASSWORD": ("콘솔 DB(PostgreSQL) 비밀번호", "dev-site-db"),
    "CONSOLE_INTERNAL_TOKEN": ("콘솔 내부 토큰 (예외 어댑터 → 콘솔)", "dev-internal-token"),
    "BRIDGE_ADMIN_TOKEN": ("브리지 관리 API 토큰 (콘솔 → 브리지)", "dev-bridge-token"),
}
# 개발 기본값과 제품 기본값. 운영 비밀값으로 쓸 수 없다
DEV_VALUES = {d for _, d in SECRET_KEYS.values()} | {"public", "admin", "changeme", "password"}
ROLES = ("viewer", "operator", "admin")
# 콘솔 application.yml의 개발 계정
DEV_USERS = {("admin", "admin"), ("operator", "operator"), ("viewer", "viewer")}
# emqx.conf(HOCON 문자열)·compose .env 에 그대로 들어가므로 따옴표·역슬래시·공백·제어문자는 받지 않는다
SECRET_OK = re.compile(r"[!#-&(-\[\]-~]{8,128}")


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


def read_secrets_file(path, reasons):
    """secretsFile(KEY=VALUE, # 주석)을 읽는다. 없거나 권한이 0600보다 넓으면 사유를 남기고 빈 값."""
    try:
        st = os.stat(path)
    except OSError as e:
        reasons.append(f"secretsFile: 읽을 수 없습니다: {path} ({e.strerror})")
        return {}
    if not stat.S_ISREG(st.st_mode):
        reasons.append(f"secretsFile: 일반 파일이 아닙니다: {path}")
        return {}
    if stat.S_IMODE(st.st_mode) & 0o077:
        reasons.append(f"secretsFile: 권한이 {stat.S_IMODE(st.st_mode):04o} 입니다. 소유자만 읽게 하세요 (chmod 600 {path})")
        return {}
    out = {}
    for n, raw in enumerate(open(path, encoding="utf-8").read().splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        k, sep, val = line.partition("=")
        if not sep or not re.fullmatch(r"[A-Z][A-Z0-9_]*", k.strip()):
            reasons.append(f"secretsFile: {n}번째 줄이 KEY=VALUE 형식이 아닙니다")
            continue
        out[k.strip()] = scalar(val)
    return out


def check_users(spec, reasons):
    """CONSOLE_USERS = 이름:{bcrypt}해시:역할[,…]. 평문 비밀번호와 개발 계정은 거부한다. 통과하면 정리한 글자."""
    users, seen = [], set()
    for item in [x.strip() for x in spec.split(",") if x.strip()]:
        name, _, rest = item.partition(":")
        secret, _, role = rest.rpartition(":")
        if not name or not secret or not role:
            reasons.append(f"CONSOLE_USERS: '{name or item}' 항목이 이름:{{bcrypt}}해시:역할 형식이 아닙니다")
            continue
        if role not in ROLES:
            reasons.append(f"CONSOLE_USERS: {name} 의 역할 '{role}' 은 {'|'.join(ROLES)} 중 하나여야 합니다")
        if (name, secret) in DEV_USERS:
            reasons.append(f"CONSOLE_USERS: 개발 계정 {name}:{secret} 은 운영 설치에서 쓸 수 없습니다")
        elif not re.fullmatch(r"\{bcrypt\}\$2[aby]\$\d\d\$[./A-Za-z0-9]{53}", secret):
            reasons.append(f"CONSOLE_USERS: {name} 의 비밀번호가 해시가 아닙니다. {{bcrypt}}$2a$… 형식으로 주세요 (평문 거부)")
        if name in seen:
            reasons.append(f"CONSOLE_USERS: 사용자 {name} 이 두 번 나옵니다")
        seen.add(name)
        users.append(f"{name}:{secret}:{role}")
    if not users and not reasons:
        reasons.append("CONSOLE_USERS: 사용자가 없습니다")
    if users and not any(u.endswith(":admin") for u in users):
        reasons.append("CONSOLE_USERS: admin 역할 사용자가 하나는 있어야 합니다")
    return ",".join(users)


def prod_secrets(v, site_file, extra, environ):
    """운영 설치(--dev 없음)의 거부 규칙. (비밀값 dict, 사유 목록)을 돌려준다. 사유가 하나라도 있으면 설치하지 않는다."""
    reasons, out = [], {}
    if v.get("ra.mode", "pki") == "dev":
        reasons.append("ra.mode: dev 는 개발 설치(--dev)에서만 쓸 수 있습니다 (내장 개발 CA, 스펙 04 §6)")
    if extra.get("IIOT_STUBS") == "1":
        reasons.append("--stubs 는 개발 설치(--dev)에서만 쓸 수 있습니다 (평문 Kafka, 개발 CA 키를 쓰는 엣지 스텁)")
    file_vals = {}
    sf = v.get("secretsFile")
    if sf:
        if not os.path.isabs(sf):
            sf = os.path.join(os.path.dirname(os.path.abspath(site_file)), sf)
        file_vals = read_secrets_file(sf, reasons)
    for key, (label, dev_default) in SECRET_KEYS.items():
        val = file_vals.get(key) or environ.get(key) or ""
        if not val:
            reasons.append(f"{key}: 값이 없습니다 — {label}. site.yaml의 secretsFile(0600) 또는 환경변수로 주세요")
        elif val in DEV_VALUES or val.startswith("dev-"):
            reasons.append(f"{key}: 개발 기본값입니다 — {label}. 운영용 값을 주세요")
        elif not SECRET_OK.fullmatch(val):
            reasons.append(f"{key}: 8–128자의 공백·따옴표·역슬래시 없는 ASCII 글자여야 합니다 — {label}")
        else:
            out[key] = val
    users = file_vals.get("CONSOLE_USERS", "")
    if not users:
        where = "환경변수로는 받지 않습니다 — " if environ.get("CONSOLE_USERS") else ""
        reasons.append(f"CONSOLE_USERS: 값이 없습니다 — {where}콘솔 사용자를 secretsFile에 이름:{{bcrypt}}해시:역할[,…] 로 주세요 "
                       "(개발 계정 admin/admin 등은 --dev 에서만. OIDC 전환은 B07)")
    else:
        out["CONSOLE_USERS"] = check_users(users, reasons)
    return out, reasons


def refuse(reasons):
    sys.stderr.write("[iiot-site] 운영 설치를 거부합니다 (--dev 없음). 사유 %d건:\n" % len(reasons))
    for r in reasons:
        sys.stderr.write(f"  - {r}\n")
    sys.stderr.write("개발 설치라면 --dev 를 붙이세요. 운영 설치 준비는 README \"운영 설치 거부 규칙\" 참고.\n")
    sys.exit(2)


def env_quote(val):
    """compose .env 값. $ 가 있으면(bcrypt 해시) 작은따옴표로 감싸 변수 치환을 막는다."""
    return f"'{val}'" if "$" in val else val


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
    dev = extra.get("IIOT_INSTALL_PROFILE") == "dev"
    stubs = extra.pop("IIOT_STUBS", None)
    if dev:
        # 개발 설치: 지금까지와 같다. 환경변수로 준 값이 있으면 그 값, 없으면 compose·application.yml의 개발 기본값
        secrets = {"EMQX_API_SECRET": os.environ.get("EMQX_API_SECRET") or SECRET_KEYS["EMQX_API_SECRET"][1]}
    else:
        secrets, reasons = prod_secrets(v, site_file, dict(extra, IIOT_STUBS=stubs or ""), os.environ)
        if reasons:
            refuse(reasons)
        v["secrets.emqxDashboardPassword"] = secrets["EMQX_DASHBOARD_PASSWORD"]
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
    if not dev:
        # 운영: 비밀값을 compose 환경 파일로 넘긴다 (.env 는 0600). 대시보드 비밀번호는 emqx.conf 에만 들어간다
        env.update({k: val for k, val in secrets.items() if k != "EMQX_DASHBOARD_PASSWORD"})
    env_path = os.path.join(out_dir, ".env")
    if os.path.exists(env_path):
        os.remove(env_path)
    with os.fdopen(os.open(env_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o644 if dev else 0o600), "w", encoding="utf-8") as f:
        for k, val in env.items():
            f.write(f"{k}={env_quote(val)}\n")
    # EMQX 관리 API 키 (콘솔 전용). 개발: EMQX_API_SECRET 환경변수 또는 개발 기본값
    with open(os.path.join(out_dir, "api_keys"), "w", encoding="utf-8") as f:
        f.write(f"site-console:{secrets['EMQX_API_SECRET']}:administrator\n")
    print(v.get("bridge.kafka.packageFile", ""))


if __name__ == "__main__":
    main()

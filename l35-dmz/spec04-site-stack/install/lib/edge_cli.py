#!/usr/bin/env python3
"""iiot-site edge — 사이트 콘솔 REST를 감싼 엣지 등록·관리 명령 (B14 (4), INTERFACES §5, S4-24, B16-8).

  iiot-site edge login [--user U] [--password-stdin]      로그인(세션 쿠키 저장). 다른 명령은 필요하면 스스로 로그인한다
  iiot-site edge logout | whoami
  iiot-site edge add EDGE --ring ring-25 [--org ORG] [--description TEXT]
  iiot-site edge config put EDGE -f edge-config.yaml        저장 (검증 결과 함께 표시. 틀린 설정도 저장은 되지만 게시는 안 된다)
  iiot-site edge config get EDGE [-o FILE]
  iiot-site edge [config] validate EDGE [-f FILE]           -f가 없으면 저장된 설정을 검증 (계약 2.0 + 팩 스키마, 장치·경로별 오류)
  iiot-site edge [config] publish EDGE                      서명해서 미러에 게시 (S4-25·S4-26: 카탈로그에 없는 팩·스키마 위반·iiot/v1은 거부)
  iiot-site edge config migrate EDGE [--apply] [-o FILE]    iiot/v1 → v2 변환 미리보기. --apply면 변환 실패가 없을 때 저장 (게시는 따로, S4-27)
  iiot-site cmdlink list [--json] | show NAME [--json]      명령 링크 팩 카탈로그 (D11, iiot/edge-cmdlink/*)
  iiot-site edge driver list [--json] | show NAME [--json]  수집 드라이버 팩 카탈로그 (D11, iiot/edge-driver/*)
  iiot-site edge code EDGE                                  등록 코드(8자 임시 번호). 엣지에서: sudo iiot-agent enroll --site 주소 → 코드 입력
  iiot-site edge pack EDGE [-o FILE]                        등록 꾸러미(새 토큰). -o 없으면 표준 출력 → iiot-agent enroll --pack -
  iiot-site edge list [--json] | show EDGE [--json]
  iiot-site edge revoke EDGE [--reason TEXT]                인증서 전부 폐기 + 브로커 세션 종료·접속 금지
  iiot-site edge reissue EDGE [-o FILE]                     폐기 + 새 꾸러미를 한 번에 (디스크 교체·키 유출 의심)
  iiot-site edge remove EDGE [--yes]                        등록 삭제 (admin). 살아 있는 인증서도 폐기한다

역할: 변경은 operator 이상, remove는 admin (콘솔과 같다). 감사 기록은 콘솔이 남긴다.
인증 (개발): 콘솔 설정 파일 사용자. 사용자·비밀번호는 환경변수 IIOT_SITE_USER / IIOT_SITE_PASSWORD, 또는 설정 파일
  ~/.config/iiot-site/cli.conf (url=, user=, password=; 권한 600), 없으면 터미널에서 묻는다. 운영은 OIDC 장치 코드 흐름(미구현).
콘솔 주소: IIOT_SITE_CONSOLE (기본 http://localhost:3001 — 콘솔 화면의 /api 프록시). 세션 쿠키: ~/.config/iiot-site/session.cookies
종료 코드: 0 성공, 1 콘솔 오류(검증 실패 포함), 2 사용법, 3 인증·권한
"""
import argparse
import getpass
import http.cookiejar
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

CONF_DIR = os.environ.get("IIOT_SITE_CLI_DIR") or os.path.join(os.path.expanduser("~"), ".config", "iiot-site")
CONF_FILE = os.path.join(CONF_DIR, "cli.conf")
COOKIE_FILE = os.path.join(CONF_DIR, "session.cookies")


class CliError(Exception):
    def __init__(self, msg, code=1):
        super().__init__(msg)
        self.code = code


def read_conf():
    conf = {}
    if os.path.isfile(CONF_FILE):
        for line in open(CONF_FILE, encoding="utf-8"):
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                k, v = line.split("=", 1)
                conf[k.strip()] = v.strip()
    return conf


class Console:
    def __init__(self, url, conf):
        self.base = url.rstrip("/")
        self.conf = conf
        os.makedirs(CONF_DIR, mode=0o700, exist_ok=True)
        self.jar = http.cookiejar.MozillaCookieJar(COOKIE_FILE)
        if os.path.isfile(COOKIE_FILE):
            try:
                self.jar.load(ignore_discard=True)
            except Exception:
                pass
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))

    def _save(self):
        self.jar.save(ignore_discard=True)
        os.chmod(COOKIE_FILE, 0o600)

    def raw(self, method, path, body=None):
        data = None if body is None else json.dumps(body).encode()
        req = urllib.request.Request(self.base + "/api" + path, data=data, method=method)
        if data is not None:
            req.add_header("Content-Type", "application/json")
        req.add_header("Accept", "application/json")
        try:
            with self.opener.open(req, timeout=60) as r:
                return r.status, r.read(), dict(r.headers)
        except urllib.error.HTTPError as e:
            return e.code, e.read(), dict(e.headers)
        except urllib.error.URLError as e:
            raise CliError(f"콘솔에 연결할 수 없습니다 ({self.base}): {e.reason}")

    def login(self, user=None, password=None):
        user = user or os.environ.get("IIOT_SITE_USER") or self.conf.get("user")
        password = password if password is not None else (os.environ.get("IIOT_SITE_PASSWORD") or self.conf.get("password"))
        if not user:
            if not sys.stdin.isatty():
                raise CliError("로그인이 필요합니다: iiot-site edge login --user <사용자> (또는 IIOT_SITE_USER/IIOT_SITE_PASSWORD)", 3)
            user = input("사용자: ").strip()
        if password is None:
            if not sys.stdin.isatty():
                raise CliError("비밀번호가 없습니다: IIOT_SITE_PASSWORD 또는 --password-stdin", 3)
            password = getpass.getpass(f"{user} 비밀번호: ")
        self.jar.clear()
        st, b, _ = self.raw("POST", "/auth/login", {"username": user, "password": password})
        if st != 200:
            raise CliError(f"로그인 실패: {msg(b, st)}", 3)
        self._save()
        return json.loads(b)

    def call(self, method, path, body=None, retry=True):
        st, b, h = self.raw(method, path, body)
        if st == 401 and retry:
            self.login()
            return self.call(method, path, body, retry=False)
        if st == 403:
            need = "admin" if method == "DELETE" else "operator"
            raise CliError(f"권한이 없습니다 (필요 역할: {need} 이상). 다른 계정으로: iiot-site edge login --user {need}", 3)
        if st >= 400:
            raise CliError(f"HTTP {st}: {msg(b, st)}")
        return (json.loads(b) if b else None), h


def msg(b, st):
    try:
        return json.loads(b).get("message") or f"HTTP {st}"
    except Exception:
        return (b or b"").decode(errors="replace")[:300] or f"HTTP {st}"


def ep(edge):
    return "/edges/" + urllib.parse.quote(edge, safe="")


def fmt_ts(ms):
    return "-" if not ms else time.strftime("%Y-%m-%d %H:%M", time.localtime(ms / 1000))


def write_secret(path, text):
    """꾸러미에는 토큰이 들어 있다: 권한 600으로 쓴다 (B14 (2))."""
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write(text)


def emit_pack(pack, out):
    text = json.dumps(pack, ensure_ascii=False, indent=2) + "\n"
    if out and out != "-":
        write_secret(out, text)
        print(f"등록 꾸러미를 {out} 에 썼습니다 (권한 600). 만료 {fmt_ts(pack.get('expiresAt'))}, 1회용", file=sys.stderr)
        print(f"엣지에서: sudo iiot-agent enroll --pack - < {out}   (등록 뒤 파일을 지우세요)", file=sys.stderr)
    else:
        sys.stdout.write(text)
        print(f"[iiot-site] 토큰은 지금 한 번만 나옵니다. 만료 {fmt_ts(pack.get('expiresAt'))}", file=sys.stderr)


def print_validation(v):
    if v.get("valid"):
        print("검증 통과")
        return 0
    errs = v.get("errors") or []
    print(f"검증 오류 {len(errs)}건:")
    issues = v.get("issues")
    if issues:
        # 장치·경로별로 묶어 보여 준다 (S4-26)
        by = {}
        for i in issues:
            by.setdefault(i.get("scope") or "config", []).append(i)
        for scope, items in by.items():
            print(f"  {'설정' if scope == 'config' else scope}")
            for i in items:
                path = i.get("path") or "-"
                print(f"    - {path + ': ' if path != '-' else ''}{i.get('message')}")
    else:
        for e in errs:
            print(f"  - {e}")
    if v.get("needsMigration"):
        print("  → iiot/v1 설정입니다. 변환: iiot-site edge config migrate <EDGE> [--apply]")
    return 1


def migrate(args, c):
    body = None
    if getattr(args, "file", None):
        body = {"yaml": open(args.file, encoding="utf-8").read()}
    path = ep(args.edge) + "/config/migrate" + ("?apply=true" if args.apply else "")
    if args.apply and args.out:
        raise CliError("--apply와 -o는 함께 쓰지 않습니다", 2)
    r, _ = c.call("POST", path, body)
    if not r.get("changed"):
        probs = r.get("problems") or []
        if probs:
            print("변환할 수 없습니다:")
            for p in probs:
                print(f"  - {p}")
            return 1
        print(r.get("message") or "이미 iiot/v2 설정입니다. 바꿀 것이 없습니다")
        return 0
    if args.out:
        open(args.out, "w", encoding="utf-8").write(r.get("yaml") or "")
        print(f"변환 결과를 {args.out} 에 썼습니다 (저장 안 함)", file=sys.stderr)
    elif not args.apply:
        sys.stdout.write(r.get("yaml") or "")
    probs = r.get("problems") or []
    if probs:
        print(f"변환 실패 {len(probs)}건 (사람이 고쳐야 합니다):", file=sys.stderr)
        for p in probs:
            print(f"  - {p}", file=sys.stderr)
    v = r.get("validation")
    if v and not v.get("valid"):
        print(f"변환 결과의 검증 오류 {len(v.get('errors') or [])}건 (고치기 전에는 게시할 수 없습니다):", file=sys.stderr)
        for e in v.get("errors") or []:
            print(f"  - {e}", file=sys.stderr)
    if args.apply:
        print("변환 결과를 저장했습니다 (게시는 iiot-site edge publish " + args.edge + ")")
        return 0
    if not probs:
        print("미리보기입니다. 저장하려면 --apply", file=sys.stderr)
    return 1 if probs else 0


def pack_list(kind, args, c):
    """D11 카탈로그 (kind: drivers | cmdlinks)."""
    r, _ = c.call("GET", "/" + kind + ("?refresh=true" if getattr(args, "refresh", False) else ""))
    if args.json:
        print(json.dumps(r, ensure_ascii=False, indent=2))
        return 0
    print(f"미러 {r.get('registry')} ({'연결' if r.get('reachable') else '불통'}) 저장소 {r.get('repoPrefix')}*  서명 키 {', '.join(r.get('keys') or []) or '없음'}")
    if r.get("message"):
        print(f"  주의: {r.get('message')}")
    print(f"{'이름':<12} {'유효':<4} {'최신':<10} {'ring 태그':<28} {'엣지':<4} 버전(서명/스키마)")
    for p in r.get(kind) or []:
        rings = " ".join(f"{k}→{v or '?'}" for k, v in (p.get("rings") or {}).items()) or "-"
        vers = " ".join(f"{v.get('version')}({'S' if v.get('signed') else '-'}{'' if v.get('usable') else '!'}/{'스키마' if v.get('hasSchema') else '없음'})"
                        for v in p.get("versions") or []) or "-"
        print(f"{p.get('name',''):<12} {'예' if p.get('valid') else '아니오':<4} {p.get('latest') or '-':<10} {rings:<28} {p.get('edgeCount',0):<4} {vers}")
        for pr in p.get("problems") or []:
            print(f"    ! {pr}")
    return 0


def pack_show(kind, args, c):
    d, _ = c.call("GET", f"/{kind}/" + urllib.parse.quote(args.name, safe=""))
    if args.json:
        print(json.dumps(d, ensure_ascii=False, indent=2))
        return 0
    print(f"{d.get('name')}  {d.get('repo')}  유효={'예' if d.get('valid') else '아니오'}  최신={d.get('latest') or '-'}")
    for pr in d.get("problems") or []:
        print(f"  ! {pr}")
    for v in d.get("versions") or []:
        rv = v.get("review") or {}
        print(f"\n버전 {v.get('version')}  {(v.get('digest') or '')[:19]}  서명={'검증됨 ' + (v.get('signedBy') or '') if v.get('signed') else '없음'}"
              f"  ring={','.join(v.get('rings') or []) or '-'}  검수={rv.get('id') or '-'}({rv.get('reviewers') or '-'}인)")
        for e in v.get("errors") or []:
            print(f"  오류: {e}")
        if v.get("schemaError"):
            print(f"  스키마: {v.get('schemaError')}")
        rows = v.get("schemaRows") or []
        if rows:
            print(f"  {'필드':<28} {'타입':<8} {'필수':<4} {'허용 값':<24} {'패턴':<24} 범위")
            for s in rows:
                print(f"  {s.get('path',''):<28} {s.get('type') or '-':<8} {'예' if s.get('required') else '':<4} "
                      f"{s.get('allowed') or '':<24} {s.get('pattern') or '':<24} {s.get('range') or ''}")
    print(f"\n쓰는 엣지 {d.get('edgeCount', 0)}:")
    for u in d.get("edges") or []:
        print(f"  {u.get('edgeNodeId'):<18} {u.get('version') or (str(u.get('ring')) + ' 따름'):<14} 장치 {u.get('devices', 0)}"
              f"{'  (v1 설정 — 변환 필요)' if u.get('needsMigration') else ''}{'  게시됨' if u.get('published') else ''}")
    return 0


def cmd(args, c):
    a = args.action
    if a == "login":
        pw = sys.stdin.readline().rstrip("\n") if args.password_stdin else None
        me = c.login(args.user, pw)
        print(f"로그인: {me.get('username')} ({me.get('role')})")
        return 0
    if a == "logout":
        c.raw("POST", "/auth/logout")
        if os.path.exists(COOKIE_FILE):
            os.remove(COOKIE_FILE)
        print("로그아웃")
        return 0
    if a == "whoami":
        me, _ = c.call("GET", "/auth/me")
        print(f"{me.get('username')} ({me.get('role')}) @ {c.base}")
        return 0
    if a == "add":
        r, _ = c.call("POST", "/edges", {"edgeNodeId": args.edge, "ring": args.ring, "org": args.org, "description": args.description})
        print(f"등록: {r.get('edgeNodeId')} ring={r.get('ring')} 상태={r.get('status')}")
        return 0
    if a == "config":
        sub = args.sub
        if sub == "put":
            yaml = open(args.file, encoding="utf-8").read()
            r, _ = c.call("PUT", ep(args.edge) + "/config", {"yaml": yaml})
            print(f"저장했습니다 ({len(yaml)} bytes)")
            return print_validation(r)
        if sub == "get":
            r, _ = c.call("GET", ep(args.edge) + "/config")
            if args.out:
                open(args.out, "w", encoding="utf-8").write(r.get("yaml") or "")
                print(f"{args.out} 에 썼습니다")
            else:
                sys.stdout.write(r.get("yaml") or "")
            return 0
        if sub == "validate":
            return validate(args, c)
        if sub == "publish":
            return publish(args, c)
        if sub == "migrate":
            return migrate(args, c)
    if a in ("cmdlink", "driver"):
        kind = "cmdlinks" if a == "cmdlink" else "drivers"
        return pack_list(kind, args, c) if args.sub == "list" else pack_show(kind, args, c)
    if a == "validate":
        return validate(args, c)
    if a == "publish":
        return publish(args, c)
    if a == "code":
        r, _ = c.call("POST", ep(args.edge) + "/code")
        print(f"등록 코드  {r.get('code')}   (엣지 {r.get('edgeNodeId')}, 만료 {fmt_ts(r.get('expiresAt'))})")
        print(f"엣지에서:  {r.get('command')}   → 물으면 코드를 입력")
        print("[iiot-site] 코드는 지금 한 번만 나옵니다. 인증서가 발급되면 닫히고, 그 전에는 5번까지 다시 쓸 수 있습니다", file=sys.stderr)
        return 0
    if a == "pack":
        r, _ = c.call("POST", ep(args.edge) + "/pack")
        emit_pack(r, args.out)
        return 0
    if a == "reissue":
        r, h = c.call("POST", ep(args.edge) + "/reissue")
        revoked = next((v for k, v in h.items() if k.lower() == "x-revoked-serials"), "")
        print(f"폐기한 인증서: {revoked or '없음'} — 브로커 세션 종료·접속 금지 (이 꾸러미로 등록해 새 인증서가 발급되면 자동 해제. 갱신으로는 풀리지 않는다)", file=sys.stderr)
        emit_pack(r, args.out)
        return 0
    if a == "revoke":
        r, _ = c.call("POST", ep(args.edge) + "/revoke", {"reason": args.reason})
        print(f"폐기: {', '.join(r.get('revoked') or []) or '살아 있는 인증서 없음'}; 접속 금지={r.get('banned')} 세션 종료={r.get('kicked')}")
        return 0
    if a == "remove":
        if not args.yes:
            if not sys.stdin.isatty():
                raise CliError("확인이 필요합니다: --yes", 2)
            if input(f"{args.edge} 등록을 삭제합니다 (인증서 폐기 포함). 엣지 ID를 다시 입력하세요: ").strip() != args.edge:
                raise CliError("입력이 다릅니다. 취소했습니다", 2)
        r, _ = c.call("DELETE", ep(args.edge))
        print(f"삭제: {args.edge}; 폐기한 인증서 {', '.join(r.get('revoked') or []) or '없음'}")
        return 0
    if a == "list":
        rows, _ = c.call("GET", "/edges")
        if args.json:
            print(json.dumps(rows, ensure_ascii=False, indent=2))
            return 0
        print(f"{'엣지':<18} {'상태':<12} {'접속':<4} {'등록대기':<9} {'토큰 만료':<16} {'인증서 잔여':<10} {'접속금지':<6} 게시")
        for r in rows:
            days = r.get("certDaysLeft")
            pub = (r.get("publishedDigest") or "-")[7:19] if r.get("publishedDigest") else "-"
            print(f"{r.get('edgeNodeId',''):<18} {str(r.get('status') or '-'):<12} {'예' if r.get('online') else '-':<4} "
                  f"{str(r.get('enrollState') or '-'):<9} {fmt_ts(r.get('tokenExpiresAt')) if r.get('enrollState') in ('PENDING','EXPIRING') else '-':<16} "
                  f"{(str(days) + '일') if days is not None else '-':<10} {'예' if r.get('brokerBanned') else '-':<6} {pub}")
        return 0
    if a == "show":
        d, _ = c.call("GET", ep(args.edge))
        if args.json:
            print(json.dumps(d, ensure_ascii=False, indent=2))
            return 0
        for k in ("edgeNodeId", "status", "ring", "org", "online", "enrollState", "tokenExpiresAt", "tokenUsedAt", "brokerBanned",
                  "certNotAfter", "certDaysLeft", "configValid", "publishedDigest", "publishedAt", "deployRev"):
            v = d.get(k)
            if k.endswith("At") or k == "certNotAfter":
                v = fmt_ts(v)
            print(f"{k:<16} {v}")
        print("인증서:")
        for ct in d.get("certs") or []:
            st = "폐기 " + fmt_ts(ct.get("revokedAt")) if ct.get("revokedAt") else ("대체됨" if ct.get("replacedBy") else "유효")
            print(f"  {ct.get('serial')}  {ct.get('issuedVia') or '-':<8} 만료 {fmt_ts(ct.get('notAfter'))}  {st}")
        print("토큰:")
        for t in (d.get("tokens") or [])[:5]:
            print(f"  #{t.get('id')} {t.get('status'):<8} 발급 {fmt_ts(t.get('createdAt'))} 만료 {fmt_ts(t.get('expiresAt'))} 사용 {fmt_ts(t.get('usedAt'))}")
        return 0
    raise CliError("알 수 없는 명령", 2)


def validate(args, c):
    if getattr(args, "file", None):
        yaml = open(args.file, encoding="utf-8").read()
    else:
        yaml = (c.call("GET", ep(args.edge) + "/config")[0] or {}).get("yaml") or ""
    r, _ = c.call("POST", ep(args.edge) + "/config/validate", {"yaml": yaml})
    return print_validation(r)


def publish(args, c):
    r, _ = c.call("POST", ep(args.edge) + "/config/publish")
    print(f"게시: {r.get('reference')} {r.get('digest')} (서명 {r.get('signatureTag')})")
    return 0


def parser():
    p = argparse.ArgumentParser(prog="iiot-site edge", description="사이트 콘솔 REST를 감싼 엣지 관리 명령 (B14 (4))",
                                formatter_class=argparse.RawDescriptionHelpFormatter, epilog=__doc__.split("\n\n", 1)[1])
    p.add_argument("--console", help="콘솔 주소 (기본 IIOT_SITE_CONSOLE 또는 http://localhost:3001)")
    s = p.add_subparsers(dest="action", required=True)
    x = s.add_parser("login"); x.add_argument("--user"); x.add_argument("--password-stdin", action="store_true")
    s.add_parser("logout"); s.add_parser("whoami")
    x = s.add_parser("add"); x.add_argument("edge"); x.add_argument("--ring", default="ring-25"); x.add_argument("--org"); x.add_argument("--description")
    x = s.add_parser("config"); cs = x.add_subparsers(dest="sub", required=True)
    y = cs.add_parser("put"); y.add_argument("edge"); y.add_argument("-f", "--file", required=True)
    y = cs.add_parser("get"); y.add_argument("edge"); y.add_argument("-o", "--out")
    y = cs.add_parser("validate"); y.add_argument("edge"); y.add_argument("-f", "--file")
    y = cs.add_parser("publish"); y.add_argument("edge")
    y = cs.add_parser("migrate", help="iiot/v1 → v2 변환 (미리보기, --apply면 저장)"); y.add_argument("edge")
    y.add_argument("--apply", action="store_true"); y.add_argument("-f", "--file", help="저장된 설정 대신 이 파일을 변환"); y.add_argument("-o", "--out")
    for name in ("cmdlink", "driver"):
        x = s.add_parser(name); ks = x.add_subparsers(dest="sub", required=True)
        y = ks.add_parser("list"); y.add_argument("--json", action="store_true"); y.add_argument("--refresh", action="store_true")
        y = ks.add_parser("show"); y.add_argument("name"); y.add_argument("--json", action="store_true")
    x = s.add_parser("validate"); x.add_argument("edge"); x.add_argument("-f", "--file")
    x = s.add_parser("publish"); x.add_argument("edge")
    x = s.add_parser("code"); x.add_argument("edge")
    x = s.add_parser("pack"); x.add_argument("edge"); x.add_argument("-o", "--out")
    x = s.add_parser("reissue"); x.add_argument("edge"); x.add_argument("-o", "--out")
    x = s.add_parser("revoke"); x.add_argument("edge"); x.add_argument("--reason")
    x = s.add_parser("remove"); x.add_argument("edge"); x.add_argument("--yes", action="store_true")
    x = s.add_parser("list"); x.add_argument("--json", action="store_true")
    x = s.add_parser("show"); x.add_argument("edge"); x.add_argument("--json", action="store_true")
    return p


def main(argv):
    args = parser().parse_args(argv)
    conf = read_conf()
    url = args.console or os.environ.get("IIOT_SITE_CONSOLE") or conf.get("url") or f"http://localhost:{os.environ.get('HOST_PORT_CONSOLE', '3001')}"
    try:
        return cmd(args, Console(url, conf))
    except CliError as e:
        print(f"[iiot-site edge] {e}", file=sys.stderr)
        return e.code
    except FileNotFoundError as e:
        print(f"[iiot-site edge] 파일 없음: {e.filename}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

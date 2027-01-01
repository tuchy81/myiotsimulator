#!/usr/bin/env python3
"""엣지 운영 매뉴얼용 "등록 코드로 등록" 터미널 캡처 (img/edge/cli-enroll-code.png).

일회용 엣지 쌍에서 실제로 등록한다: 사이트 콘솔에서 등록 코드를 발급받고, 의사 터미널(pty)로
`docker exec -it <엣지 호스트> iiot-agent enroll --site <주소>` 를 띄워 사람이 하듯 코드를 쳐 넣는다.
틀린 코드 한 번(종료 10) → 맞는 코드(등록·첫 동기화, 종료 0) 순서로 찍는다.

사용: python3 docs/manuals/capture/capture-enroll-code.py [엣지 ID] [사이트 주소]
      기본: WELD-EDGE-014 est.p03.local   (먼저 integration/edges.sh up WELD-EDGE-014 로 쌍을 만든다)
주의: 상태를 바꾼다. 그 엣지를 unenroll --purge 하고 콘솔에서 재발급(옛 인증서 폐기)한 뒤 새 코드로 다시 등록한다.
      운영 중으로 두는 엣지(WELD-EDGE-012/013)에는 쓰지 않는다 (거부한다). 화면의 코드는 등록이 끝나면 닫힌 것이다.
필요: pip install --user pyte wcwidth, docs/manuals/tools 의 node_modules, 통합 스택(콘솔 http://localhost:3001)
"""
import fcntl
import http.cookiejar
import json
import os
import pty
import select
import struct
import subprocess
import sys
import termios
import time
import urllib.request

import pyte

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
MAN = os.path.dirname(HERE)
TOOLS = os.path.join(MAN, "tools")
OUT_TXT = os.path.join(HERE, "out-edge", "cli-enroll-code.txt")
OUT_IMG = os.path.join(MAN, "img", "edge", "cli-enroll-code.png")

EDGE = sys.argv[1] if len(sys.argv) > 1 else "WELD-EDGE-014"
SITE = sys.argv[2] if len(sys.argv) > 2 else "est.p03.local"
CONTAINER = "iiot-edge-host-" + EDGE.lower()
API = os.environ.get("SITE_CONSOLE", "http://localhost:3001") + "/api"
COLS, ROWS = 118, 200
if EDGE in ("WELD-EDGE-012", "WELD-EDGE-013"):
    sys.exit(f"{EDGE} 는 운영 중으로 두는 엣지다. 일회용 쌍(예: WELD-EDGE-014)을 쓴다")

opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))


def api(method, path, body=None):
    req = urllib.request.Request(API + path, method=method, data=None if body is None else json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json"})
    with opener.open(req, timeout=30) as r:
        return json.loads(r.read() or b"{}")


def run_pty(argv, answers, timeout=420):
    """argv 를 pty 에서 돌린다. answers = [(기다릴 글자, 쳐 넣을 줄)]. (화면 텍스트, 종료 코드)."""
    from importlib import import_module
    argv0, sys.argv = sys.argv, sys.argv[:1]      # capture-edge.py 는 불러올 때 제 인자를 읽는다
    dump = import_module("capture-edge").dump     # pyte 화면 → ANSI 텍스트 (같은 모양으로 찍는다)
    sys.argv = argv0
    screen = pyte.Screen(COLS, ROWS)
    stream = pyte.ByteStream(screen)
    pid, fd = pty.fork()
    if pid == 0:
        os.execvp(argv[0], argv)
    fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", ROWS, COLS, 0, 0))
    raw, pending, end = b"", list(answers), time.time() + timeout
    while time.time() < end:
        r, _, _ = select.select([fd], [], [], 0.2)
        if r:
            try:
                data = os.read(fd, 65536)
            except OSError:
                break
            if not data:
                break
            raw += data
            stream.feed(data)
        if pending and pending[0][0].encode() in raw:
            time.sleep(0.8)
            os.write(fd, (pending.pop(0)[1] + "\r").encode())
    _, status = os.waitpid(pid, 0)
    return dump(screen), os.waitstatus_to_exitcode(status)


def main():
    api("POST", "/auth/login", {"username": "operator", "password": "operator"})
    # 깨끗한 PC 상태로: 로컬 등록 해제 + 사이트에서 옛 인증서 폐기(재발급). 재발급이 내는 꾸러미는 쓰지 않는다
    subprocess.run(["docker", "exec", CONTAINER, "iiot-agent", "unenroll", "--purge", "--yes"], capture_output=True)
    api("POST", f"/edges/{EDGE}/reissue")
    code = api("POST", f"/edges/{EDGE}/code")["code"]
    cmd = f"iiot-agent enroll --site {SITE}"
    argv = ["docker", "exec", "-it", "-e", "TERM=xterm-256color", CONTAINER, "iiot-agent", "enroll", "--site", SITE]
    txt = ""
    for answer in ("ZZZZ-9999", code):
        body, rc = run_pty(argv, [("등록 코드: ", answer)])
        print(f"{cmd} ({'틀린 코드' if answer != code else '맞는 코드'}): 종료 코드 {rc}")
        txt += f"\x1b[32m#\x1b[0m sudo {cmd}\n{body}\x1b[2m(종료 코드 {rc})\x1b[0m\n\n"
    with open(OUT_TXT, "w", encoding="utf-8") as f:
        f.write(txt)
    subprocess.run(["node", os.path.join(TOOLS, "term2png.js"), OUT_TXT, OUT_IMG, "--cols", str(COLS),
                    "--title", f"{CONTAINER} — {cmd}"], check=True, cwd=TOOLS, stdout=subprocess.DEVNULL)
    print("PNG", OUT_IMG)


if __name__ == "__main__":
    main()

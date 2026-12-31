#!/usr/bin/env python3
"""엣지 운영 매뉴얼용 `iiot-agent ui` 대화형 화면 캡처.

의사 터미널(pty)에서 `docker exec -it <엣지 호스트> iiot-agent ui` 를 띄우고, pyte 터미널 에뮬레이터로
화면을 재구성한 뒤 키(↓ Enter Esc s n u c a l L ? q)를 보내며 화면마다 ANSI 텍스트로 떨군다.
떨군 텍스트는 docs/manuals/tools/term2png.js 로 PNG 가 된다 (이 스크립트가 마지막에 부른다).

사용: python3 docs/manuals/capture/capture-edge.py [엣지 호스트 컨테이너] [열] [행] [--no-cli] [--no-ui]
      기본: iiot-edge-host-weld-edge-013 100 30
      --no-cli 없이 실행하면 조회 명령(status, cert show, sync --check, sync, preflight, diag …)의 출력도
      cli-*.png 로 만든다. 변경 명령은 --help 출력만 찍는다. --render-only 는 저장된 출력(out-edge/*.txt)으로 PNG 만 다시 만든다.
      --only=cli-help,cli-ui-once 처럼 주면 CLI 출력 가운데 그 이름만 다시 찍는다.
필요: pip install --user pyte,  docs/manuals/tools 의 node_modules
안전: 변경 조작은 실행하지 않는다. 확인 물음(지금 동기화, 롤백, 재시작)을 보이려고 키를 누른 뒤에는 바로 Esc 로 취소한다.
"""
import os
import pty
import re
import select
import subprocess
import sys
import time
import fcntl
import termios
import struct

import pyte

HERE = os.path.dirname(os.path.abspath(__file__))
MAN = os.path.dirname(HERE)
OUT_TXT = os.path.join(HERE, "out-edge")
OUT_IMG = os.path.join(MAN, "img", "edge")
TOOLS = os.path.join(MAN, "tools")

FLAGS = {a for a in sys.argv[1:] if a.startswith("--")}
ARGS = [a for a in sys.argv[1:] if not a.startswith("--")]
CONTAINER = ARGS[0] if len(ARGS) > 0 else "iiot-edge-host-weld-edge-013"
COLS = int(ARGS[1]) if len(ARGS) > 1 else 100
ROWS = int(ARGS[2]) if len(ARGS) > 2 else 30
ROOT = os.path.dirname(os.path.dirname(MAN))
EDGE_ID = "WELD-EDGE-013"

# (파일 이름, 화면에 보일 명령, 실제 실행 인자, 폭)  — 모두 조회이거나 --help 다. sync 는 허용된 수동 동기화.
AG = ["docker", "exec", CONTAINER, "iiot-agent"]
CLI = [
    ("cli-help", "iiot-agent --help", AG + ["--help"], 100),
    ("cli-status", "iiot-agent status", AG + ["status"], 150),
    ("cli-ui-once", "iiot-agent ui --once", AG + ["ui", "--once"], 80),
    ("cli-preflight", "iiot-agent preflight", AG + ["preflight"], 90),
    ("cli-cert-show", "iiot-agent cert show", AG + ["cert", "show"], 100),
    ("cli-config-show", "iiot-agent config show", AG + ["config", "show"], 120),
    ("cli-driver-ls", "iiot-agent driver ls", AG + ["driver", "ls"], 80),
    ("cli-driver-show", "iiot-agent driver show opcua", AG + ["driver", "show", "opcua"], 100),
    ("cli-cmdlink-ls", "iiot-agent cmdlink ls", AG + ["cmdlink", "ls"], 90),
    ("cli-cmdlink-show", "iiot-agent cmdlink show opcua", AG + ["cmdlink", "show", "opcua"], 110),
    ("cli-cmd-switch-show", "iiot-agent local cmd-switch show", AG + ["local", "cmd-switch", "show"], 80),
    ("cli-sync-check", "iiot-agent sync --check", AG + ["sync", "--check"], 80),
    ("cli-sync", "iiot-agent sync", AG + ["sync"], 150),
    ("cli-logs-cmd", "iiot-agent logs cmd --tail 30 | grep CommandProcessor   (시각·수준·내용만 추림)",
     ["sh", "-c", f"docker exec {CONTAINER} iiot-agent logs cmd --tail 30 | grep CommandProcessor"
      " | sed -E 's/^cmd-1 +[|] ([^ ]+) +([A-Z]+) .*CommandProcessor +: /\\1 \\2 /'"], 140),
    ("cli-diag", "iiot-agent diag --out /tmp/iiot-diag-manual.tar.gz && tar tzf /tmp/iiot-diag-manual.tar.gz",
     ["docker", "exec", CONTAINER, "sh", "-c",
      "iiot-agent diag --out /tmp/iiot-diag-manual.tar.gz && tar tzf /tmp/iiot-diag-manual.tar.gz"], 90),
    ("cli-help-sync", "iiot-agent sync --help", AG + ["sync", "--help"], 80),
    ("cli-help-renew", "iiot-agent renew --help", AG + ["renew", "--help"], 80),
    ("cli-help-unenroll", "iiot-agent unenroll --help", AG + ["unenroll", "--help"], 80),
    ("cli-help-enroll", "iiot-agent enroll --help", AG + ["enroll", "--help"], 90),
    ("cli-edges-ls", "integration/edges.sh ls", [os.path.join(ROOT, "integration", "edges.sh"), "ls"], 90),
    ("cli-edges-help", "integration/edges.sh help", [os.path.join(ROOT, "integration", "edges.sh"), "help"], 90),
]


def display_width(text):
    """ANSI 를 뺀 줄들 가운데 가장 넓은 화면 폭 (한글 2칸)."""
    from wcwidth import wcswidth
    plain = re.sub(r"\x1b\[[0-9;]*m", "", text)
    return max((max(wcswidth(l), len(l)) for l in plain.splitlines()), default=0)


WRAP = 140   # 이보다 넓은 줄은 그림에서만 접는다 (PDF 에서 글자가 너무 작아지지 않게)


def hard_wrap(text, width):
    from wcwidth import wcwidth
    out = []
    for line in text.split("\n"):
        if "\x1b" in line or display_width(line) <= width:
            out.append(line)
            continue
        cur, w = "", 0
        for ch in line:
            cw = max(wcwidth(ch), 1)
            if w + cw > width:
                out.append(cur)
                cur, w = "  ", 2
            cur += ch
            w += cw
        out.append(cur)
    return "\n".join(out)


ONLY = next((set(a.split("=", 1)[1].split(",")) for a in FLAGS if a.startswith("--only=")), None)


def capture_cli():
    for name, shown, argv, cols in CLI:
        if ONLY is not None and name not in ONLY:
            continue
        path = os.path.join(OUT_TXT, name + ".txt")
        if "--render-only" in FLAGS and os.path.exists(path):
            txt = open(path, encoding="utf-8").read()
        else:
            r = subprocess.run(argv, capture_output=True, text=True)
            body = (r.stdout + r.stderr).rstrip("\n")
            txt = f"\x1b[32m#\x1b[0m {shown}\n{body}\n\x1b[2m(종료 코드 {r.returncode})\x1b[0m\n"
            with open(path, "w", encoding="utf-8") as f:
                f.write(txt)
            print(f"{name}: 종료 코드 {r.returncode}")
        txt = hard_wrap(txt, WRAP)
        cols = max(cols, display_width(txt) + 1)   # 잘리지 않게 넓힌다
        render = os.path.join(OUT_TXT, "." + name + ".render.txt")
        with open(render, "w", encoding="utf-8") as f:
            f.write(txt)
        subprocess.run(["node", os.path.join(TOOLS, "term2png.js"), render, os.path.join(OUT_IMG, name + ".png"),
                        "--cols", str(cols), "--title", f"{CONTAINER} — {shown.split(' &&')[0]}"],
                       check=True, cwd=TOOLS, stdout=subprocess.DEVNULL)
        os.remove(render)


KEYS = {"up": "\x1b[A", "down": "\x1b[B", "enter": "\r", "esc": "\x1b", "tab": "\t"}

SGR_FG = {"black": 30, "red": 31, "green": 32, "brown": 33, "blue": 34, "magenta": 35, "cyan": 36, "white": 37,
          "brightblack": 90, "brightred": 91, "brightgreen": 92, "brightbrown": 93, "brightblue": 94,
          "brightmagenta": 95, "brightcyan": 96, "brightwhite": 97}


def dump(screen):
    """pyte 화면 → ANSI 색이 든 텍스트 (넓은 글자 자리표시 칸은 건너뛴다)."""
    lines = []
    for y in range(screen.lines):
        row = screen.buffer[y]
        out, cur = [], None
        # 줄 끝의 빈칸은 버리되, 반전·바탕색이 칠해진 칸(선택 줄, 머리줄)은 남긴다
        last = -1
        for x in range(screen.columns):
            ch = row[x]
            if ch.data not in ("", " ") or ch.reverse or ch.bg != "default":
                last = x
        for x in range(last + 1):
            ch = row[x]
            if ch.data == "":
                continue
            attr = (ch.fg, ch.bg, ch.bold, ch.reverse)
            if attr != cur:
                codes = [0]
                if ch.bold:
                    codes.append(1)
                if ch.reverse:
                    codes.append(7)
                if ch.fg in SGR_FG:
                    codes.append(SGR_FG[ch.fg])
                if ch.bg in SGR_FG:
                    codes.append(SGR_FG[ch.bg] + 10)
                out.append("\x1b[" + ";".join(map(str, codes)) + "m")
                cur = attr
            out.append(ch.data)
        lines.append("".join(out) + "\x1b[0m")
    while lines and lines[-1] in ("\x1b[0m", ""):
        lines.pop()
    return "\n".join(lines) + "\n"


class Session:
    def __init__(self):
        self.screen = pyte.Screen(COLS, ROWS)
        self.stream = pyte.ByteStream(self.screen)
        pid, fd = pty.fork()
        if pid == 0:
            os.execvp("docker", ["docker", "exec", "-it", "-e", "TERM=xterm-256color", CONTAINER, "iiot-agent", "ui"])
        self.pid, self.fd = pid, fd
        fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", ROWS, COLS, 0, 0))

    def pump(self, seconds):
        end = time.time() + seconds
        while time.time() < end:
            r, _, _ = select.select([self.fd], [], [], 0.1)
            if r:
                try:
                    data = os.read(self.fd, 65536)
                except OSError:
                    return
                if not data:
                    return
                self.stream.feed(data)

    def key(self, k, wait=1.5):
        os.write(self.fd, KEYS.get(k, k).encode())
        self.pump(wait)

    def shot(self, name):
        path = os.path.join(OUT_TXT, name + ".txt")
        with open(path, "w", encoding="utf-8") as f:
            f.write(dump(self.screen))
        print("screen:", path)
        return path


def main():
    os.makedirs(OUT_TXT, exist_ok=True)
    os.makedirs(OUT_IMG, exist_ok=True)
    if "--no-cli" not in FLAGS:
        capture_cli()
    if "--no-ui" not in FLAGS:
        capture_ui()


def capture_ui():
    s = Session()
    s.pump(6)                       # 첫 그리기 + 지표 한 번
    shots = []
    shots.append(s.shot("ui-home"))             # 홈: 첫 컨테이너(uplink)가 선택돼 있다
    s.key("enter", 4)                            # 컨테이너 상세 (uplink)
    shots.append(s.shot("ui-service"))
    s.key("l", 3)                                # 그 컨테이너 로그
    shots.append(s.shot("ui-service-logs"))
    s.key("esc")                                 # 상세로
    s.key("esc")                                 # 홈으로
    for _ in range(5):                           # uplink → localbus → health → cmd → collector-demo → collector-opcua
        s.key("down", 0.4)
    s.key("enter", 4)                            # 수집 컨테이너 상세 (설비)
    shots.append(s.shot("ui-service-collector"))
    s.key("esc")
    s.key("r", 1.5)                              # 재시작: 이름 물음만 보이고 취소
    shots.append(s.shot("ui-restart-prompt"))
    s.key("esc", 1.5)
    s.key("s", 2)                                # 동기화 화면
    shots.append(s.shot("ui-sync"))
    s.key("s", 1.5)                              # 지금 동기화: 물음만 보이고 취소
    shots.append(s.shot("ui-sync-prompt"))
    s.key("esc", 1.5)
    s.key("b", 1.5)                              # 롤백: 물음(또는 "직전 릴리스가 없다")만 보이고 취소
    shots.append(s.shot("ui-rollback-prompt"))
    s.key("esc", 1.5)
    s.key("esc")
    s.key("n", 2)                                # 인증서 화면
    shots.append(s.shot("ui-cert"))
    s.key("esc")
    s.key("u", 2)                                # 저널·업링크
    shots.append(s.shot("ui-journal"))
    s.key("esc")
    s.key("c", 2)                                # 명령
    shots.append(s.shot("ui-cmd"))
    s.key("esc")
    s.key("a", 3)                                # 에이전트 로그
    shots.append(s.shot("ui-agent-log"))
    s.key("esc")
    s.key("?", 1.5)
    shots.append(s.shot("ui-help"))
    s.key("esc")
    s.key("L", 1.5)                              # English
    shots.append(s.shot("ui-home-en"))
    s.key("L", 1.5)
    s.key("q", 1.5)
    try:
        os.waitpid(s.pid, 0)
    except ChildProcessError:
        pass

    for path in shots:
        name = os.path.splitext(os.path.basename(path))[0]
        subprocess.run(["node", os.path.join(TOOLS, "term2png.js"), path, os.path.join(OUT_IMG, name + ".png"),
                        "--cols", str(COLS), "--title", f"{CONTAINER} — iiot-agent ui ({COLS}x{ROWS})"],
                       check=True, cwd=TOOLS)


if __name__ == "__main__":
    main()

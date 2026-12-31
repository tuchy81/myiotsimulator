# 표준 입력의 줄을 화면 폭(한글 2칸) 기준으로 접는다. 사용: python3 wrapw.py <폭>
import sys, unicodedata
w = int(sys.argv[1])
for line in sys.stdin.read().splitlines():
    cur, n = '', 0
    for ch in line:
        cw = 2 if unicodedata.east_asian_width(ch) in 'WF' else 1
        if n + cw > w:
            print(cur); cur, n = '', 0
        cur += ch; n += cw
    print(cur)

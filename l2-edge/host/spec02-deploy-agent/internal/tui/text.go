// Package tui 는 엣지 PC 관리 화면(대시보드) `iiot-agent ui` 다 (B14 (8), 아키텍처 §6.9).
// 터미널 raw 모드와 크기 조회에만 golang.org/x/term 을 쓰고 화면은 ANSI 이스케이프로 직접 그린다 (TUI 프레임워크 없음).
package tui

import (
	"strings"
	"unicode/utf8"
)

// runeWidth 는 터미널에서 차지하는 칸 수다. 한글·한자·전각은 2칸, 결합 문자는 0칸, 나머지 1칸.
func runeWidth(r rune) int {
	switch {
	case r == 0 || r < 32 || r == 0x7f:
		return 0
	case r >= 0x0300 && r <= 0x036F, r == 0x200B, r == 0x200D:
		return 0
	case r >= 0x1100 && r <= 0x115F, r >= 0x2E80 && r <= 0x303E, r >= 0x3041 && r <= 0x33FF,
		r >= 0x3400 && r <= 0x4DBF, r >= 0x4E00 && r <= 0x9FFF, r >= 0xA000 && r <= 0xA4CF,
		r >= 0xAC00 && r <= 0xD7A3, r >= 0xF900 && r <= 0xFAFF, r >= 0xFE30 && r <= 0xFE4F,
		r >= 0xFF00 && r <= 0xFF60, r >= 0xFFE0 && r <= 0xFFE6, r >= 0x3130 && r <= 0x318F:
		return 2
	}
	return 1
}

// Width 는 문자열의 표시 폭이다. ANSI 색 이스케이프는 세지 않는다.
func Width(s string) int {
	w := 0
	esc := false
	for _, r := range s {
		if esc {
			if r >= '@' && r <= '~' && r != '[' {
				esc = false
			}
			continue
		}
		if r == 0x1b {
			esc = true
			continue
		}
		w += runeWidth(r)
	}
	return w
}

// Fit 은 표시 폭 w 에 맞게 자르거나 공백으로 채운다. 잘리면 끝에 "…".
func Fit(s string, w int) string {
	if w <= 0 {
		return ""
	}
	cw := Width(s)
	if cw <= w {
		return s + strings.Repeat(" ", w-cw)
	}
	return Trunc(s, w)
}

// Trunc 은 표시 폭 w 를 넘으면 자른다 (채우지 않는다). 색 이스케이프는 보존하고 끝에서 색을 되돌린다.
func Trunc(s string, w int) string {
	if Width(s) <= w {
		return s
	}
	var b strings.Builder
	cw := 0
	esc := false
	colored := false
	for i := 0; i < len(s); {
		r, n := utf8.DecodeRuneInString(s[i:])
		if esc {
			b.WriteRune(r)
			if r >= '@' && r <= '~' && r != '[' {
				esc = false
			}
			i += n
			continue
		}
		if r == 0x1b {
			esc, colored = true, true
			b.WriteRune(r)
			i += n
			continue
		}
		rw := runeWidth(r)
		if cw+rw > w-1 {
			break
		}
		b.WriteRune(r)
		cw += rw
		i += n
	}
	b.WriteString("…")
	cw++
	if colored {
		b.WriteString(reset)
	}
	return b.String() + strings.Repeat(" ", max(0, w-cw))
}

// Pad 는 왼쪽 정렬 칸 맞춤이다 (Fit 과 같지만 이름이 표 짜기에 읽기 좋다).
func Pad(s string, w int) string { return Fit(s, w) }

// PadL 은 오른쪽 정렬이다.
func PadL(s string, w int) string {
	cw := Width(s)
	if cw >= w {
		return s
	}
	return strings.Repeat(" ", w-cw) + s
}

// Rule 은 "─ 제목 ───…" 구분선이다.
func Rule(title string, w int) string {
	s := "─ " + title + " "
	if title == "" {
		s = ""
	}
	return s + strings.Repeat("─", max(0, w-Width(s)))
}

// ---- 색 (색에만 기대지 않는다: 상태는 항상 글자로도 쓴다) ----

const (
	reset  = "\x1b[0m"
	green  = "\x1b[32m"
	red    = "\x1b[31m"
	yellow = "\x1b[33m"
	cyan   = "\x1b[36m"
	bold   = "\x1b[1m"
	dim    = "\x1b[2m"
	invert = "\x1b[7m"
	banner = "\x1b[1;97;44m" // 머리줄: 파란 바탕에 흰 글자
)

// painter 는 색과 언어를 정한다. on 이 false 면 색 이스케이프를 쓰지 않는다 (--once, 터미널 아님).
type painter struct {
	on   bool
	lang string // "" 또는 "ko" 는 한국어, "en" 은 영어
}

func (p painter) c(color, s string) string {
	if !p.on || s == "" {
		return s
	}
	return color + s + reset
}

// plain 은 색만 끈 painter 다 (반전 줄 안에서 색이 반전을 끊지 않게).
func (p painter) plain() painter { return painter{lang: p.lang} }

// status 는 상태 글자에 색을 입힌다. 글자는 언어에 맞게 옮길 뿐 그대로 쓴다.
func (p painter) status(s string) string {
	switch s {
	case "RUNNING", "healthy", "running", "연결", "LIVE", "online", "성공", "PASS", "완료", "켜짐", "ok", "실행 중":
		return p.c(green, p.t(s))
	case "DEGRADED", "starting", "HOLD", "REPLAY", "CONGESTED", "WARN", "ROLLED_BACK", "SYNCING", "대기", "ENROLLED", "restarting", "partial", "진행":
		return p.c(yellow, p.t(s))
	case "unhealthy", "exited", "dead", "끊김", "offline", "실패", "FAIL", "CONFIG_INVALID", "UNENROLLED", "상태 정보 지연", "중지",
		"failed", "rolled_back":
		return p.c(red, p.t(s))
	}
	return p.t(s)
}

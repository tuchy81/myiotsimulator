package agent

import (
	"encoding/json"
	"os"
	"os/user"
	"path/filepath"
	"strings"
	"time"

	"github.com/myiot/iiot-agent/internal/config"
)

// AuditEntry 는 /var/log/iiot-agent-audit.log 한 줄이다 (INTERFACES §2: ts, user, op, args, result).
type AuditEntry struct {
	Ts     string   `json:"ts"`
	User   string   `json:"user"`
	Op     string   `json:"op"`
	Args   []string `json:"args"`
	Result string   `json:"result"`
}

// OSUser 는 실행한 사람의 OS 계정이다. sudo 로 실행했으면 원래 계정 (공용 계정 금지 원칙, B14 (3)).
func OSUser() string {
	if u := os.Getenv("SUDO_USER"); u != "" {
		return u
	}
	if u, err := user.Current(); err == nil && u.Username != "" {
		return u.Username
	}
	if u := os.Getenv("USER"); u != "" {
		return u
	}
	return "uid:" + itoa(os.Getuid())
}

func itoa(n int) string { b, _ := json.Marshal(n); return string(b) }

// SanitizeArgs 는 감사 기록에 남길 인자에서 비밀값을 지운다 (토큰은 디스크·로그에 남기지 않는다).
func SanitizeArgs(args []string) []string {
	out := make([]string, 0, len(args))
	skip := false
	for _, a := range args {
		if skip {
			out = append(out, "***")
			skip = false
			continue
		}
		k := strings.TrimLeft(a, "-")
		if strings.HasPrefix(a, "-") && (k == "token" || k == "password" || k == "code") {
			out = append(out, a)
			skip = true
			continue
		}
		if strings.HasPrefix(a, "-") && (strings.HasPrefix(k, "token=") || strings.HasPrefix(k, "password=") || strings.HasPrefix(k, "code=")) {
			out = append(out, a[:strings.Index(a, "=")+1]+"***")
			continue
		}
		out = append(out, a)
	}
	return out
}

func (a *Agent) lastLocalOpFile() string { return filepath.Join(a.P.StateDir(), "last-local-op") }

// Audit 는 변경 명령 1건을 감사 기록에 남기고 lastLocalOp 를 갱신한다 (다음 헬스 주기에 _sys/last_local_op 로 올라간다).
// result 는 "ok" 또는 "exit N: 사유" 다.
func (a *Agent) Audit(op string, args []string, result string) {
	now := a.Now().UTC()
	e := AuditEntry{Ts: now.Format(time.RFC3339), User: OSUser(), Op: op, Args: SanitizeArgs(args), Result: result}
	if e.Args == nil {
		e.Args = []string{}
	}
	b, _ := json.Marshal(e)
	if err := os.MkdirAll(filepath.Dir(a.P.AuditLog()), 0o755); err == nil {
		if f, err := os.OpenFile(a.P.AuditLog(), os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o640); err == nil {
			f.Write(append(b, '\n'))
			f.Close()
		} else {
			a.logf("감사 기록을 쓰지 못했다: %v", err)
		}
	}
	short := result
	if i := strings.IndexByte(short, ':'); i > 0 {
		short = short[:i]
	}
	op1 := e.Ts + " " + e.User + " " + op + " " + short
	config.WriteFileAtomic(a.lastLocalOpFile(), []byte(op1+"\n"), 0o644)
	// 지표 파일에도 바로 반영한다 (데몬이 다음 헬스 주기에 다시 쓴다)
	if raw, err := os.ReadFile(a.P.MetricsFile()); err == nil {
		var m map[string]interface{}
		if json.Unmarshal(raw, &m) == nil {
			m["lastLocalOp"] = op1
			if nb, err := json.Marshal(m); err == nil {
				config.WriteFileAtomic(a.P.MetricsFile(), append(nb, '\n'), 0o644)
			}
		}
	}
}

// LastLocalOp 는 마지막 로컬 변경 명령 요약 ("<ts> <user> <op> <result>") 이다. 없으면 "".
func (a *Agent) LastLocalOp() string {
	b, err := os.ReadFile(a.lastLocalOpFile())
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(b))
}

// AuditResult 는 오류를 감사 기록의 result 문자열로 바꾼다.
func AuditResult(err error) string {
	if err == nil {
		return "ok"
	}
	msg := err.Error()
	if len(msg) > 200 {
		msg = msg[:200]
	}
	return "exit " + itoa(CodeOf(err)) + ": " + msg
}

// ensureStatusDir 는 C05 가 edge-status.json 을 쓸 /run/iiot/status 를 compose up 전에 만든다 (B14 (8), IF-7).
// 없으면 Docker 가 root 소유로 만들어 비-root(uid 1001) health 컨테이너가 쓰지 못한다.
// 이 디렉터리만 읽기·쓰기로 붙고 /run/iiot 의 나머지는 읽기 전용이다.
func (a *Agent) ensureStatusDir() {
	d := filepath.Dir(a.P.EdgeStatusFile())
	if err := os.MkdirAll(d, 0o755); err != nil {
		return
	}
	if err := os.Chown(d, 1001, 1001); err != nil {
		_ = os.Chmod(d, 0o777) // root 가 아니어서 chown 이 안 되는 시험 환경
	}
}

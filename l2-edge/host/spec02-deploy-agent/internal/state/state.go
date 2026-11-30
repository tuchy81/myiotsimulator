// Package state 는 /var/lib/iiot/agent/state.json 과 상태 기계 (스펙 02 §5) 를 담는다.
package state

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"

	"github.com/myiot/iiot-agent/internal/config"
)

type Name string

const (
	Unenrolled    Name = "UNENROLLED"
	Enrolled      Name = "ENROLLED"
	Syncing       Name = "SYNCING"
	Running       Name = "RUNNING"
	Degraded      Name = "DEGRADED"
	RolledBack    Name = "ROLLED_BACK"
	ConfigInvalid Name = "CONFIG_INVALID"
)

// 스펙 02 §5 의 전이 표. 시작 전이(재기동 뒤 SYNCING → 이전 상태 복구)는 Recover 가 따로 다룬다.
var allowed = map[Name][]Name{
	Unenrolled:    {Enrolled},
	Enrolled:      {Syncing},
	Syncing:       {Running, RolledBack, ConfigInvalid, Enrolled, Degraded},
	Running:       {Syncing, Degraded},
	Degraded:      {Running, Syncing},
	RolledBack:    {Syncing},
	ConfigInvalid: {Syncing},
}

func CanTransition(from, to Name) bool {
	if from == to {
		return true
	}
	for _, t := range allowed[from] {
		if t == to {
			return true
		}
	}
	return false
}

// Pair 는 적용 단위다: 공통 번들 다이제스트 + 엣지 설정 다이제스트.
type Pair struct {
	DeployRev string `json:"deployRev"`
	ConfigRev string `json:"configRev"`
}

func (p Pair) Key() string    { return p.DeployRev + "|" + p.ConfigRev }
func (p Pair) Empty() bool    { return p.DeployRev == "" || p.ConfigRev == "" }
func (p Pair) String() string { return p.Key() }

type ApplyResult struct {
	Ts      int64  `json:"ts"`
	Pair    Pair   `json:"pair"`
	Result  string `json:"result"` // ok, rolled_back, failed
	Message string `json:"message,omitempty"`
}

type State struct {
	State Name `json:"state"`
	// SYNCING 에 들어가기 직전 상태. 적용 도중 전원이 꺼졌을 때 되돌릴 값이다.
	PrevState Name `json:"prevState,omitempty"`
	Pair
	Ring     string `json:"ring,omitempty"`
	Previous *Pair  `json:"previous,omitempty"`
	// Pending 이 남아 있으면 적용이 끝나지 않은 것이다. 다음 기동에서 1단계부터 다시 한다 (스펙 02 §6.3).
	Pending *Pair `json:"pending,omitempty"`
	// 헬스 게이트에 실패한 조합. 같은 다이제스트는 다시 시도하지 않는다.
	Failed []string `json:"failed,omitempty"`
	// 서명·정책·버전 검사에서 거부한 번들 다이제스트와 이유.
	Rejected map[string]string `json:"rejected,omitempty"`
	// 검증에 실패한 엣지 설정 다이제스트 (CONFIG_INVALID).
	InvalidConfig       string         `json:"invalidConfig,omitempty"`
	InvalidConfigReason string         `json:"invalidConfigReason,omitempty"`
	LastApply           *ApplyResult   `json:"lastApply,omitempty"`
	LastSyncTs          int64          `json:"lastSyncTs,omitempty"`
	LastSyncError       string         `json:"lastSyncError,omitempty"`
	RetryCount          int            `json:"retryCount"`
	CertRenewFailures   int            `json:"certRenewFailures"`
	LastCertCheckTs     int64          `json:"lastCertCheckTs,omitempty"`
	AgentRestarts       map[string]int `json:"agentRestarts,omitempty"` // 서비스별 에이전트가 한 재시작 수
	DegradedReasons     []string       `json:"degradedReasons,omitempty"`
}

func Load(path string) (*State, error) {
	b, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return &State{State: Unenrolled}, nil
	}
	if err != nil {
		return nil, err
	}
	var s State
	if err := json.Unmarshal(b, &s); err != nil {
		return nil, fmt.Errorf("state.json: %w", err)
	}
	if s.State == "" {
		s.State = Unenrolled
	}
	return &s, nil
}

func (s *State) Save(path string) error {
	b, err := json.MarshalIndent(s, "", "  ")
	if err != nil {
		return err
	}
	return config.WriteFileAtomic(path, append(b, '\n'), 0o600)
}

// To 는 전이 표를 지키며 상태를 바꾼다. SYNCING 으로 갈 때 직전 상태를 적어 둔다.
func (s *State) To(n Name) error {
	if !CanTransition(s.State, n) {
		return fmt.Errorf("invalid state transition %s -> %s", s.State, n)
	}
	if n == Syncing && s.State != Syncing {
		s.PrevState = s.State
	}
	s.State = n
	return nil
}

// Recover 는 기동 때 부른다. SYNCING 으로 남아 있으면 적용 도중 끊긴 것이므로 직전 상태로 되돌린다.
// Pending 은 그대로 두어 호출자가 적용을 처음부터 다시 하게 한다. 되돌렸으면 true.
func (s *State) Recover() bool {
	if s.State != Syncing {
		return false
	}
	p := s.PrevState
	if p == "" || p == Syncing {
		if s.Pair.Empty() {
			p = Enrolled
		} else {
			p = Running
		}
	}
	s.State = p
	return true
}

func (s *State) IsFailed(p Pair) bool {
	for _, k := range s.Failed {
		if k == p.Key() {
			return true
		}
	}
	return false
}

func (s *State) MarkFailed(p Pair) {
	if !s.IsFailed(p) {
		s.Failed = append(s.Failed, p.Key())
	}
	if len(s.Failed) > 20 {
		s.Failed = s.Failed[len(s.Failed)-20:]
	}
}

func (s *State) Reject(digest, reason string) {
	if s.Rejected == nil {
		s.Rejected = map[string]string{}
	}
	if len(s.Rejected) > 20 {
		s.Rejected = map[string]string{}
	}
	s.Rejected[digest] = reason
}

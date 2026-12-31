// Package state 는 /var/lib/iiot/agent/state.json 과 상태 기계 (스펙 02 §5) 를 담는다.
package state

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"strings"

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

// Pair 는 적용 단위다: 공통 번들 다이제스트 + 엣지 설정 다이제스트 + 드라이버 다이제스트 목록 (B05, 아키텍처 §12.1)
// + 명령 링크 다이제스트 목록 (B16-4, INTERFACES-v2.3 §3). 이름은 예전 그대로 둔다 (state.json 호환).
type Pair struct {
	DeployRev string    `json:"deployRev"`
	ConfigRev string    `json:"configRev"`
	Drivers   DriverSet `json:"drivers,omitempty"`
	// CmdLinks 는 명령 링크 이름 → 팩 다이제스트다 (state.json 의 cmdlinks{name: digest}).
	CmdLinks DriverSet `json:"cmdlinks,omitempty"`
}

// Key: 드라이버·명령 링크가 없으면 예전 형식("bundle|config")과 같다.
func (p Pair) Key() string {
	k := p.DeployRev + "|" + p.ConfigRev
	if p.Drivers != "" || p.CmdLinks != "" {
		k += "|" + string(p.Drivers)
	}
	if p.CmdLinks != "" {
		k += "|cmd:" + string(p.CmdLinks)
	}
	return k
}

// Base 는 드라이버·명령 링크를 뺀 (번들, 설정) 조합이다.
func (p Pair) Base() Pair { return Pair{DeployRev: p.DeployRev, ConfigRev: p.ConfigRev} }

func (p Pair) Empty() bool    { return p.DeployRev == "" || p.ConfigRev == "" }
func (p Pair) String() string { return p.Key() }

type ApplyResult struct {
	Ts      int64  `json:"ts"`
	Pair    Pair   `json:"pair"`
	Result  string `json:"result"` // ok, rolled_back, failed
	Message string `json:"message,omitempty"`
}

// SyncRecord 는 동기화 1회의 결과다 (ui 동기화 상세, 최근 10회).
type SyncRecord struct {
	Ts      int64  `json:"ts"`
	EndTs   int64  `json:"endTs"`
	Trigger string `json:"trigger"` // auto | manual | check
	Result  string `json:"result"`  // ok | no_change | failed | rolled_back | partial | busy
	Summary string `json:"summary,omitempty"`
	Pair    Pair   `json:"pair"`
}

// RenewRecord 는 인증서 갱신 1회의 결과다.
type RenewRecord struct {
	Ts       int64  `json:"ts"`
	Trigger  string `json:"trigger"` // auto | manual
	Result   string `json:"result"`  // ok | failed | rate_limited
	Serial   string `json:"serial,omitempty"`
	NotAfter string `json:"notAfter,omitempty"`
	Message  string `json:"message,omitempty"`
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
	// AgentVersion 은 이 상태를 마지막으로 쓴 에이전트 버전이다. 버전이 바뀌면 거부·실패 기록을 지운다 (OnAgentVersion).
	AgentVersion string `json:"agentVersion,omitempty"`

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

	// 마지막 동기화가 끝난 시각. 데몬의 다음 자동 동기화 = 이 값 + sync 간격 (B14 (9)).
	LastSyncEndTs int64         `json:"lastSyncEndTs,omitempty"`
	SyncHistory   []SyncRecord  `json:"syncHistory,omitempty"`
	RenewHistory  []RenewRecord `json:"renewHistory,omitempty"`
	// 드라이버 (B05): 거부한 팩 다이제스트와 이유, 헬스 게이트에 실패한 name@digest, 드라이버별 직전 다이제스트,
	// 개발 빌드의 무서명 로컬 설치(이름 → 다이제스트).
	RejectedDrivers map[string]string `json:"rejectedDrivers,omitempty"`
	FailedDrivers   []string          `json:"failedDrivers,omitempty"`
	PrevDrivers     map[string]string `json:"prevDrivers,omitempty"`
	DevDrivers      map[string]string `json:"devDrivers,omitempty"`
	// 명령 링크 (B16-4): 드라이버와 같은 뜻의 기록.
	RejectedCmdLinks map[string]string `json:"rejectedCmdLinks,omitempty"`
	FailedCmdLinks   []string          `json:"failedCmdLinks,omitempty"`
	PrevCmdLinks     map[string]string `json:"prevCmdLinks,omitempty"`
	DevCmdLinks      map[string]string `json:"devCmdLinks,omitempty"`
}

// IsCmdLinkFailed: 지금 적용돼 돌고 있는 다이제스트는 (예전에 실패했어도 --retry-failed 로 성공했으므로) 실패로 보지 않는다.
func (s *State) IsCmdLinkFailed(name, digest string) bool {
	if s.Pair.CmdLinks.Get(name) == digest {
		return false
	}
	for _, k := range s.FailedCmdLinks {
		if k == name+"@"+digest {
			return true
		}
	}
	return false
}

func (s *State) MarkCmdLinkFailed(name, digest string) {
	if !s.IsCmdLinkFailed(name, digest) {
		s.FailedCmdLinks = append(s.FailedCmdLinks, name+"@"+digest)
	}
	if len(s.FailedCmdLinks) > 20 {
		s.FailedCmdLinks = s.FailedCmdLinks[len(s.FailedCmdLinks)-20:]
	}
}

func (s *State) RejectCmdLink(digest, reason string) {
	if s.RejectedCmdLinks == nil || len(s.RejectedCmdLinks) > 20 {
		s.RejectedCmdLinks = map[string]string{}
	}
	s.RejectedCmdLinks[digest] = reason
}

// AddSync 는 동기화 기록을 남긴다 (최근 10개).
func (s *State) AddSync(r SyncRecord) {
	s.SyncHistory = append(s.SyncHistory, r)
	if len(s.SyncHistory) > 10 {
		s.SyncHistory = s.SyncHistory[len(s.SyncHistory)-10:]
	}
}

// AddRenew 는 갱신 기록을 남긴다 (최근 10개).
func (s *State) AddRenew(r RenewRecord) {
	s.RenewHistory = append(s.RenewHistory, r)
	if len(s.RenewHistory) > 10 {
		s.RenewHistory = s.RenewHistory[len(s.RenewHistory)-10:]
	}
}

// IsDriverFailed: 지금 적용돼 돌고 있는 다이제스트는 (예전에 실패했어도 --retry-failed 로 성공했으므로) 실패로 보지 않는다.
// 이것이 없으면 재시도로 성공한 드라이버 때문에 이후 모든 자동 동기화가 종료 20으로 끝난다 (통합 시험에서 찾음).
func (s *State) IsDriverFailed(name, digest string) bool {
	if s.Pair.Drivers.Get(name) == digest {
		return false
	}
	for _, k := range s.FailedDrivers {
		if k == name+"@"+digest {
			return true
		}
	}
	return false
}

func (s *State) MarkDriverFailed(name, digest string) {
	if !s.IsDriverFailed(name, digest) {
		s.FailedDrivers = append(s.FailedDrivers, name+"@"+digest)
	}
	if len(s.FailedDrivers) > 20 {
		s.FailedDrivers = s.FailedDrivers[len(s.FailedDrivers)-20:]
	}
}

func (s *State) RejectDriver(digest, reason string) {
	if s.RejectedDrivers == nil || len(s.RejectedDrivers) > 20 {
		s.RejectedDrivers = map[string]string{}
	}
	s.RejectedDrivers[digest] = reason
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

// ClearAppliedFailures 는 지금 적용된 조합(Pair)의 드라이버·명령 링크 다이제스트에 남은 실패 기록을 지운다.
// --retry-failed 로 성공한 뒤에도 status·ui 의 실패 개수에 남아 있지 않게 한다 (매뉴얼 작성 중 찾음).
func (s *State) ClearAppliedFailures() {
	keep := func(list []string, cur DriverSet) []string {
		out := list[:0]
		for _, k := range list {
			i := strings.LastIndex(k, "@")
			if i > 0 && cur.Get(k[:i]) == k[i+1:] {
				continue
			}
			out = append(out, k)
		}
		return out
	}
	s.FailedDrivers = keep(s.FailedDrivers, s.Pair.Drivers)
	s.FailedCmdLinks = keep(s.FailedCmdLinks, s.Pair.CmdLinks)
}

// OnAgentVersion 은 에이전트 버전이 바뀌었으면 거부·실패 기록을 지우고 true 를 돌려준다.
// 번들이 minAgentVer 때문에 거부된 뒤 에이전트를 올려도 그 기록 때문에 영영 다시 시도하지 않는 것을 막는다
// (B08: "엣지는 번들을 거부하고 에이전트 갱신을 기다림"). 실패 기록도 에이전트 결함 때문일 수 있어 함께 지운다.
func (s *State) OnAgentVersion(v string) bool {
	if s.AgentVersion == v {
		return false
	}
	changed := s.AgentVersion != "" || len(s.Rejected) > 0 || len(s.Failed) > 0 || len(s.RejectedDrivers) > 0 ||
		len(s.RejectedCmdLinks) > 0 || len(s.FailedDrivers) > 0 || len(s.FailedCmdLinks) > 0
	s.AgentVersion = v
	s.Rejected, s.RejectedDrivers, s.RejectedCmdLinks = nil, nil, nil
	s.Failed, s.FailedDrivers, s.FailedCmdLinks = nil, nil, nil
	return changed
}

package state

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestTransitions(t *testing.T) {
	ok := [][2]Name{{Unenrolled, Enrolled}, {Enrolled, Syncing}, {Syncing, Running}, {Syncing, RolledBack}, {RolledBack, Syncing},
		{Running, Syncing}, {Running, Degraded}, {Degraded, Running}, {Syncing, ConfigInvalid}, {ConfigInvalid, Syncing}}
	for _, p := range ok {
		if !CanTransition(p[0], p[1]) {
			t.Errorf("%s -> %s must be allowed", p[0], p[1])
		}
	}
	bad := [][2]Name{{Unenrolled, Running}, {Unenrolled, Syncing}, {Enrolled, Running}, {Running, RolledBack}, {RolledBack, Running},
		{ConfigInvalid, Running}, {Running, ConfigInvalid}, {Degraded, RolledBack}}
	for _, p := range bad {
		if CanTransition(p[0], p[1]) {
			t.Errorf("%s -> %s must be rejected", p[0], p[1])
		}
	}
	s := &State{State: Running}
	if err := s.To(RolledBack); err == nil {
		t.Fatal("want error")
	}
	if err := s.To(Syncing); err != nil || s.PrevState != Running {
		t.Fatalf("%v %s", err, s.PrevState)
	}
}

func TestRecoverAndPersist(t *testing.T) {
	p := filepath.Join(t.TempDir(), "agent", "state.json")
	s, err := Load(p)
	if err != nil || s.State != Unenrolled {
		t.Fatalf("%v %v", err, s)
	}
	s.To(Enrolled)
	s.To(Syncing)
	s.Pending = &Pair{DeployRev: "sha256:b", ConfigRev: "sha256:c"}
	if err := s.Save(p); err != nil {
		t.Fatal(err)
	}
	// 전원 차단 뒤 재기동
	s2, _ := Load(p)
	if s2.State != Syncing || s2.Pending == nil {
		t.Fatalf("%+v", s2)
	}
	if !s2.Recover() || s2.State != Enrolled {
		t.Fatalf("recover: %s", s2.State)
	}
	s3 := &State{State: Syncing, Pair: Pair{DeployRev: "sha256:a", ConfigRev: "sha256:c"}}
	s3.Recover()
	if s3.State != Running {
		t.Fatalf("recover without prevState: %s", s3.State)
	}
}

func TestFailedNotRetried(t *testing.T) {
	s := &State{}
	p := Pair{DeployRev: "sha256:b", ConfigRev: "sha256:c"}
	if s.IsFailed(p) {
		t.Fatal()
	}
	s.MarkFailed(p)
	s.MarkFailed(p)
	if !s.IsFailed(p) || len(s.Failed) != 1 || s.IsFailed(Pair{DeployRev: "sha256:b", ConfigRev: "sha256:d"}) {
		t.Fatalf("%v", s.Failed)
	}
}

// B05: 조합에 드라이버 다이제스트가 들어간다. state.json 에는 객체로 쓰고, 드라이버가 없으면 예전 키와 같다.
func TestDriverSet(t *testing.T) {
	p := Pair{DeployRev: "sha256:a", ConfigRev: "sha256:c"}
	if p.Key() != "sha256:a|sha256:c" {
		t.Fatal(p.Key())
	}
	p.Drivers = NewDriverSet(map[string]string{"xgt": "sha256:x", "opcua": "sha256:o"})
	if string(p.Drivers) != "opcua=sha256:o,xgt=sha256:x" || p.Drivers.Get("xgt") != "sha256:x" {
		t.Fatal(p.Drivers)
	}
	s := &State{State: Running, Pair: p}
	path := filepath.Join(t.TempDir(), "state.json")
	if err := s.Save(path); err != nil {
		t.Fatal(err)
	}
	raw, _ := os.ReadFile(path)
	if !strings.Contains(string(raw), `"drivers": {`) || !strings.Contains(string(raw), `"xgt": "sha256:x"`) {
		t.Fatalf("%s", raw)
	}
	s2, err := Load(path)
	if err != nil || s2.Pair != p {
		t.Fatalf("%v %+v", err, s2.Pair)
	}
	if q := p.Drivers.With("xgt", ""); q.Get("xgt") != "" || q.Get("opcua") == "" {
		t.Fatal(q)
	}
}

// 재시도로 성공해 지금 돌고 있는 드라이버·명령 링크 다이제스트는 실패 기록이 남아 있어도 실패로 보지 않는다.
func TestRunningPackIsNotFailed(t *testing.T) {
	s := &State{}
	s.MarkDriverFailed("demo", "sha256:aa")
	s.MarkCmdLinkFailed("opcua", "sha256:bb")
	if !s.IsDriverFailed("demo", "sha256:aa") || !s.IsCmdLinkFailed("opcua", "sha256:bb") {
		t.Fatal("failed marks must hold before apply")
	}
	s.Pair.Drivers = s.Pair.Drivers.With("demo", "sha256:aa")
	s.Pair.CmdLinks = s.Pair.CmdLinks.With("opcua", "sha256:bb")
	if s.IsDriverFailed("demo", "sha256:aa") || s.IsCmdLinkFailed("opcua", "sha256:bb") {
		t.Fatal("running digests must not count as failed")
	}
}

func TestClearAppliedFailures(t *testing.T) {
	s := &State{}
	s.MarkDriverFailed("demo", "sha256:aa")
	s.MarkDriverFailed("xgt", "sha256:cc")
	s.MarkCmdLinkFailed("opcua", "sha256:bb")
	s.Pair.Drivers = s.Pair.Drivers.With("demo", "sha256:aa")
	s.Pair.CmdLinks = s.Pair.CmdLinks.With("opcua", "sha256:bb")
	s.ClearAppliedFailures()
	if len(s.FailedDrivers) != 1 || s.FailedDrivers[0] != "xgt@sha256:cc" || len(s.FailedCmdLinks) != 0 {
		t.Fatalf("drivers=%v links=%v", s.FailedDrivers, s.FailedCmdLinks)
	}
}

// 통합 확인에서 찾음: minAgentVer 로 거부된 번들은 에이전트를 올린 뒤 다시 시도돼야 한다.
func TestOnAgentVersionClearsRejections(t *testing.T) {
	s := &State{AgentVersion: "2.0.0", Rejected: map[string]string{"sha256:cb": "bundle requires agent >= 2.1.0"}}
	s.MarkDriverFailed("demo", "sha256:aa")
	if !s.OnAgentVersion("2.1.0") || len(s.Rejected) != 0 || len(s.FailedDrivers) != 0 || s.AgentVersion != "2.1.0" {
		t.Fatalf("%+v", s)
	}
	s.Rejected = map[string]string{"sha256:dd": "signature"}
	if s.OnAgentVersion("2.1.0") || len(s.Rejected) != 1 {
		t.Fatal("same version must keep records")
	}
}

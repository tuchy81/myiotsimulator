package state

import (
	"path/filepath"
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
	s.Pending = &Pair{"sha256:b", "sha256:c"}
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
	s3 := &State{State: Syncing, Pair: Pair{"sha256:a", "sha256:c"}}
	s3.Recover()
	if s3.State != Running {
		t.Fatalf("recover without prevState: %s", s3.State)
	}
}

func TestFailedNotRetried(t *testing.T) {
	s := &State{}
	p := Pair{"sha256:b", "sha256:c"}
	if s.IsFailed(p) {
		t.Fatal()
	}
	s.MarkFailed(p)
	s.MarkFailed(p)
	if !s.IsFailed(p) || len(s.Failed) != 1 || s.IsFailed(Pair{"sha256:b", "sha256:d"}) {
		t.Fatalf("%v", s.Failed)
	}
}

package agent

import (
	"archive/tar"
	"bytes"
	"compress/gzip"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"os/exec"
	"strings"
	"time"

	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/state"
	"github.com/myiot/iiot-agent/internal/version"
)

type Status struct {
	State               state.Name         `json:"state"`
	AgentVersion        string             `json:"agentVersion"`
	Dev                 bool               `json:"dev,omitempty"`
	EdgeNodeID          string             `json:"edgeNodeId,omitempty"`
	Registry            string             `json:"registry,omitempty"`
	RA                  string             `json:"ra,omitempty"`
	Ring                string             `json:"ring,omitempty"`
	DeployRev           string             `json:"deployRev"`
	ConfigRev           string             `json:"configRev"`
	Previous            *state.Pair        `json:"previous,omitempty"`
	CertNotAfter        string             `json:"certNotAfter,omitempty"`
	CertDaysLeft        int                `json:"certDaysLeft"`
	CertRenewFailures   int                `json:"certRenewFailures"`
	Containers          []ContainerMetrics `json:"containers"`
	Unhealthy           int                `json:"unhealthy"`
	LastSyncTs          int64              `json:"lastSyncTs,omitempty"`
	LastSyncError       string             `json:"lastSyncError,omitempty"`
	LastApply           *state.ApplyResult `json:"lastApply,omitempty"`
	InvalidConfig       string             `json:"invalidConfig,omitempty"`
	InvalidConfigReason string             `json:"invalidConfigReason,omitempty"`
	DegradedReasons     []string           `json:"degradedReasons,omitempty"`
	RetryCount          int                `json:"retryCount"`
}

// OK 는 status 종료 코드 0 의 조건이다: RUNNING 이고 모든 컨테이너가 healthy.
func (s *Status) OK() bool {
	if s.State != state.Running || len(s.Containers) == 0 {
		return false
	}
	for _, c := range s.Containers {
		if c.State != "running" || (c.Health != "healthy" && c.Health != "none") {
			return false
		}
	}
	return true
}

func (a *Agent) Status(ctx context.Context) (*Status, error) {
	st, err := a.loadState()
	if err != nil {
		return nil, err
	}
	s := &Status{State: st.State, AgentVersion: version.Version, Dev: a.Dev, Ring: st.Ring, DeployRev: st.DeployRev, ConfigRev: st.ConfigRev,
		Previous: st.Previous, CertRenewFailures: st.CertRenewFailures, LastSyncTs: st.LastSyncTs, LastSyncError: st.LastSyncError,
		LastApply: st.LastApply, InvalidConfig: st.InvalidConfig, InvalidConfigReason: st.InvalidConfigReason,
		DegradedReasons: st.DegradedReasons, RetryCount: st.RetryCount, Containers: []ContainerMetrics{}}
	if cfg, err := config.Load(a.P.AgentYAML()); err == nil {
		s.EdgeNodeID, s.Registry, s.RA = cfg.EdgeNodeID, cfg.Registry, cfg.RA
	}
	cert, err := a.LoadCert()
	if err != nil {
		s.State = state.Unenrolled
		return s, nil
	}
	s.CertNotAfter = cert.NotAfter.UTC().Format(time.RFC3339)
	s.CertDaysLeft = a.certDaysLeft(cert)
	if cs, err := a.Docker.Containers(ctx); err == nil {
		for _, c := range cs {
			if c.Health == "unhealthy" {
				s.Unhealthy++
			}
			s.Containers = append(s.Containers, ContainerMetrics{Name: c.Service, State: c.State, Health: c.Health, Restarts: c.Restarts + st.AgentRestarts[c.Service]})
		}
	}
	return s, nil
}

func (s *Status) Text() string {
	var b strings.Builder
	f := func(k, v string) { fmt.Fprintf(&b, "%-14s %s\n", k, v) }
	f("state", string(s.State))
	f("agent", s.AgentVersion+map[bool]string{true: " (dev)", false: ""}[s.Dev])
	if s.EdgeNodeID != "" {
		f("edge", s.EdgeNodeID)
		f("registry", s.Registry)
		f("ra", s.RA)
	}
	f("deployRev", s.DeployRev)
	f("configRev", s.ConfigRev)
	if s.Ring != "" {
		f("ring", s.Ring)
	}
	if s.CertNotAfter != "" {
		f("certificate", fmt.Sprintf("%d days left (until %s), renew failures %d", s.CertDaysLeft, s.CertNotAfter, s.CertRenewFailures))
	}
	if s.LastSyncTs > 0 {
		f("lastSync", time.UnixMilli(s.LastSyncTs).UTC().Format(time.RFC3339))
	}
	if s.LastSyncError != "" {
		f("lastSyncError", s.LastSyncError)
	}
	if s.InvalidConfig != "" {
		f("invalidConfig", s.InvalidConfig+" ("+s.InvalidConfigReason+")")
	}
	if s.LastApply != nil {
		f("lastApply", s.LastApply.Result+" "+s.LastApply.Pair.DeployRev+" "+s.LastApply.Message)
	}
	if len(s.DegradedReasons) > 0 {
		f("degraded", strings.Join(s.DegradedReasons, ", "))
	}
	for _, c := range s.Containers {
		f("container", fmt.Sprintf("%-20s %-10s %-10s restarts=%d", c.Name, c.State, c.Health, c.Restarts))
	}
	return b.String()
}

// Diag 는 진단 묶음(tar.gz)을 만든다: 상태, 최근 로그, compose 상태. 키·인증서 본문·토큰은 넣지 않는다.
func (a *Agent) Diag(ctx context.Context, out string) error {
	var buf bytes.Buffer
	gz := gzip.NewWriter(&buf)
	tw := tar.NewWriter(gz)
	add := func(name string, data []byte) {
		tw.WriteHeader(&tar.Header{Name: "iiot-diag/" + name, Mode: 0o600, Size: int64(len(data)), ModTime: a.Now()})
		tw.Write(data)
	}
	if s, err := a.Status(ctx); err == nil {
		b, _ := json.MarshalIndent(s, "", "  ")
		add("status.json", b)
	}
	for name, p := range map[string]string{"state.json": a.P.StateFile(), "agent.yaml": a.P.AgentYAML(), "host-metrics.json": a.P.MetricsFile(),
		"render.env": a.P.Current() + "/render/.env", "bundle.yaml": a.P.Current() + "/bundle.yaml"} {
		if b, err := os.ReadFile(p); err == nil {
			add(name, b)
		}
	}
	docker := func(name string, args ...string) {
		b, err := a.Docker.Raw(ctx, args...)
		if err != nil {
			b = append(b, []byte("\nerror: "+err.Error()+"\n")...)
		}
		add(name, b)
	}
	docker("docker-version.txt", "version")
	docker("compose-ps.txt", "compose", "-p", "iiot-edge", "ps", "-a")
	docker("compose-logs.txt", "compose", "-p", "iiot-edge", "logs", "--no-color", "--tail", "200")
	// 에이전트 로그: journald, 없으면 IIOT_AGENT_LOG 파일의 끝부분
	cctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	if b, err := exec.CommandContext(cctx, "journalctl", "-u", "iiot-agent", "-n", "500", "--no-pager").Output(); err == nil {
		add("agent-log.txt", b)
	} else if p := os.Getenv("IIOT_AGENT_LOG"); p != "" {
		if f, err := os.Open(p); err == nil {
			if fi, _ := f.Stat(); fi != nil && fi.Size() > 256<<10 {
				f.Seek(-256<<10, io.SeekEnd)
			}
			b, _ := io.ReadAll(f)
			f.Close()
			add("agent-log.txt", b)
		}
	}
	if err := tw.Close(); err != nil {
		return err
	}
	if err := gz.Close(); err != nil {
		return err
	}
	return os.WriteFile(out, buf.Bytes(), 0o600)
}

// Package config 는 /etc/iiot/agent.yaml (스펙 02 §3) 을 읽고 쓴다.
package config

import (
	"fmt"
	"os"
	"path/filepath"
	"time"

	"gopkg.in/yaml.v3"
)

// Duration 은 "5m", "30s" 같은 YAML 값을 읽는다.
type Duration time.Duration

func (d Duration) D() time.Duration { return time.Duration(d) }

func (d Duration) MarshalYAML() (interface{}, error) { return time.Duration(d).String(), nil }

func (d *Duration) UnmarshalYAML(n *yaml.Node) error {
	v, err := time.ParseDuration(n.Value)
	if err != nil {
		return fmt.Errorf("invalid duration %q", n.Value)
	}
	*d = Duration(v)
	return nil
}

type Intervals struct {
	Sync      Duration `yaml:"sync"`
	Health    Duration `yaml:"health"`
	CertCheck Duration `yaml:"certCheck"`
}

type Agent struct {
	EdgeNodeID        string    `yaml:"edgeNodeId"`
	Registry          string    `yaml:"registry"`
	RA                string    `yaml:"ra"`
	Intervals         Intervals `yaml:"intervals"`
	HealthGateSeconds int       `yaml:"healthGateSeconds"`
	KeepReleases      int       `yaml:"keepReleases"`
	// 아래 둘은 개발 환경 전용 (CONVENTIONS §6). 운영 빌드는 값이 있으면 실행을 거부한다.
	Dev               bool `yaml:"dev,omitempty"`
	RegistryPlainHTTP bool `yaml:"registryPlainHttp,omitempty"`
}

func Defaults() Agent {
	return Agent{
		Intervals:         Intervals{Sync: Duration(5 * time.Minute), Health: Duration(30 * time.Second), CertCheck: Duration(24 * time.Hour)},
		HealthGateSeconds: 120,
		KeepReleases:      3,
	}
}

func (a *Agent) applyDefaults() {
	d := Defaults()
	if a.Intervals.Sync <= 0 {
		a.Intervals.Sync = d.Intervals.Sync
	}
	if a.Intervals.Health <= 0 {
		a.Intervals.Health = d.Intervals.Health
	}
	if a.Intervals.CertCheck <= 0 {
		a.Intervals.CertCheck = d.Intervals.CertCheck
	}
	if a.HealthGateSeconds <= 0 {
		a.HealthGateSeconds = d.HealthGateSeconds
	}
	if a.KeepReleases <= 0 {
		a.KeepReleases = d.KeepReleases
	}
}

func Load(path string) (*Agent, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var a Agent
	if err := yaml.Unmarshal(b, &a); err != nil {
		return nil, fmt.Errorf("agent.yaml: %w", err)
	}
	a.applyDefaults()
	if a.EdgeNodeID == "" || a.Registry == "" || a.RA == "" {
		return nil, fmt.Errorf("agent.yaml: edgeNodeId, registry, ra are required")
	}
	return &a, nil
}

func Save(path string, a *Agent) error {
	a.applyDefaults()
	b, err := yaml.Marshal(a)
	if err != nil {
		return err
	}
	return WriteFileAtomic(path, b, 0o644)
}

// WriteFileAtomic 은 임시 파일에 쓰고 이름을 바꾼다. 읽는 쪽이 반쯤 쓰인 파일을 보지 않는다.
func WriteFileAtomic(path string, data []byte, mode os.FileMode) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	f, err := os.CreateTemp(filepath.Dir(path), "."+filepath.Base(path)+".tmp-*")
	if err != nil {
		return err
	}
	tmp := f.Name()
	if _, err := f.Write(data); err != nil {
		f.Close()
		os.Remove(tmp)
		return err
	}
	if err := f.Chmod(mode); err != nil {
		f.Close()
		os.Remove(tmp)
		return err
	}
	if err := f.Sync(); err != nil {
		f.Close()
		os.Remove(tmp)
		return err
	}
	f.Close()
	if err := os.Rename(tmp, path); err != nil {
		os.Remove(tmp)
		return err
	}
	return nil
}

// Package dockerx 는 docker / docker compose 명령 실행을 감싼다 (스펙 02 §2: 컨테이너 제어는 `docker compose` 명령).
package dockerx

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

// ProjectName 은 엣지 컨테이너의 Compose 프로젝트 이름이다 (아키텍처 §6.1).
const ProjectName = "iiot-edge"

// Project 는 compose.yaml 과 render/.env 가 있는 디렉터리다 (보통 /opt/iiot/current).
type Project struct{ Dir string }

type Container struct {
	ID        string
	Name      string
	Service   string
	State     string // running, exited, restarting, paused, created, dead
	Health    string // healthy, unhealthy, starting, none
	Restarts  int
	StartedAt time.Time
	Mounts    []string // bind mount 원본 경로
	Image     string   // 이미지 참조 (ui 서비스 상세)
}

type Docker interface {
	ComposePull(ctx context.Context, p Project) error
	// ComposeUp: up -d --wait --wait-timeout N --remove-orphans
	ComposeUp(ctx context.Context, p Project, waitTimeoutSec int) error
	ComposeDown(ctx context.Context, p Project) error
	// ComposeImages: 변수 치환을 끝낸 이미지 이름 목록 (모든 프로파일)
	ComposeImages(ctx context.Context, p Project) ([]string, error)
	// ComposeServices: 켜진 프로파일의 서비스 이름
	ComposeServices(ctx context.Context, p Project) ([]string, error)
	// Containers: 프로젝트 iiot-edge 의 컨테이너 전부 (정지 포함)
	Containers(ctx context.Context) ([]Container, error)
	Restart(ctx context.Context, id string) error
	// Signal: docker kill -s SIG id (로컬 버스 SIGHUP 재적재, B16-7)
	Signal(ctx context.Context, id, sig string) error
	// Exec: docker exec id args… 의 종료 코드와 출력. 실행 자체가 안 되면 err.
	Exec(ctx context.Context, id string, args ...string) (int, []byte, error)
	Remove(ctx context.Context, id string) error
	Version(ctx context.Context) string
	// Raw 는 진단용이다.
	Raw(ctx context.Context, args ...string) ([]byte, error)
}

type CLI struct {
	Bin string // 기본 docker
}

func (c *CLI) bin() string {
	if c.Bin == "" {
		return "docker"
	}
	return c.Bin
}

func tail(b []byte, n int) string {
	s := strings.TrimSpace(string(b))
	if len(s) > n {
		s = "…" + s[len(s)-n:]
	}
	return s
}

func (c *CLI) run(ctx context.Context, timeout time.Duration, args ...string) ([]byte, error) {
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, c.bin(), args...)
	var out, errb bytes.Buffer
	cmd.Stdout, cmd.Stderr = &out, &errb
	if err := cmd.Run(); err != nil {
		return out.Bytes(), fmt.Errorf("docker %s: %v: %s", strings.Join(args[:min(len(args), 8)], " "), err, tail(errb.Bytes(), 600))
	}
	return out.Bytes(), nil
}

// DriversFile 은 C15 가 만드는 드라이버 서비스 파일이다 (INTERFACES §1.3). 있으면 compose.yaml 위에 겹친다.
const DriversFile = "render/compose.drivers.yaml"

// CmdFile 은 C15 가 만드는 명령 링크 덧씌움 파일이다 (B16-4, INTERFACES-v2.3 §3). 있으면 마지막에 겹친다.
const CmdFile = "render/compose.cmd.yaml"

// ComposeArgs: docker compose --env-file render/.env -f compose.yaml [-f render/compose.drivers.yaml] [-f render/compose.cmd.yaml] …
func ComposeArgs(p Project, rest ...string) []string {
	a := []string{"compose", "-p", ProjectName, "--project-directory", p.Dir,
		"--env-file", filepath.Join(p.Dir, "render", ".env"), "-f", filepath.Join(p.Dir, "compose.yaml")}
	for _, f := range []string{DriversFile, CmdFile} {
		if _, err := os.Stat(filepath.Join(p.Dir, f)); err == nil {
			a = append(a, "-f", filepath.Join(p.Dir, f))
		}
	}
	return append(a, rest...)
}

func composeArgs(p Project, rest ...string) []string { return ComposeArgs(p, rest...) }

func (c *CLI) ComposePull(ctx context.Context, p Project) error {
	_, err := c.run(ctx, 20*time.Minute, composeArgs(p, "pull", "--quiet")...)
	return err
}

func (c *CLI) ComposeUp(ctx context.Context, p Project, wait int) error {
	_, err := c.run(ctx, time.Duration(wait+120)*time.Second,
		composeArgs(p, "up", "-d", "--wait", "--wait-timeout", strconv.Itoa(wait), "--remove-orphans")...)
	return err
}

func (c *CLI) ComposeDown(ctx context.Context, p Project) error {
	_, err := c.run(ctx, 3*time.Minute, composeArgs(p, "--profile", "*", "down", "--remove-orphans")...)
	return err
}

func lines(b []byte) []string {
	var out []string
	for _, l := range strings.Split(string(b), "\n") {
		if l = strings.TrimSpace(l); l != "" {
			out = append(out, l)
		}
	}
	return out
}

func (c *CLI) ComposeImages(ctx context.Context, p Project) ([]string, error) {
	b, err := c.run(ctx, time.Minute, composeArgs(p, "--profile", "*", "config", "--images")...)
	return lines(b), err
}

func (c *CLI) ComposeServices(ctx context.Context, p Project) ([]string, error) {
	b, err := c.run(ctx, time.Minute, composeArgs(p, "config", "--services")...)
	return lines(b), err
}

type inspect struct {
	ID           string `json:"Id"`
	Name         string
	RestartCount int
	State        struct {
		Status    string
		StartedAt string
		Health    *struct{ Status string }
	}
	Config struct {
		Labels map[string]string
		Image  string
	}
	Mounts []struct{ Type, Source string }
}

func (c *CLI) Containers(ctx context.Context) ([]Container, error) {
	ids, err := c.run(ctx, 30*time.Second, "ps", "-aq", "--no-trunc", "--filter", "label=com.docker.compose.project="+ProjectName)
	if err != nil {
		return nil, err
	}
	idl := lines(ids)
	if len(idl) == 0 {
		return nil, nil
	}
	b, err := c.run(ctx, 30*time.Second, append([]string{"inspect"}, idl...)...)
	if err != nil && len(b) == 0 {
		return nil, err
	}
	var ins []inspect
	if err := json.Unmarshal(b, &ins); err != nil {
		return nil, fmt.Errorf("docker inspect: %w", err)
	}
	var out []Container
	for _, i := range ins {
		ct := Container{ID: i.ID, Name: strings.TrimPrefix(i.Name, "/"), Service: i.Config.Labels["com.docker.compose.service"],
			State: i.State.Status, Health: "none", Restarts: i.RestartCount, Image: i.Config.Image}
		if i.State.Health != nil && i.State.Health.Status != "" {
			ct.Health = i.State.Health.Status
		}
		ct.StartedAt, _ = time.Parse(time.RFC3339Nano, i.State.StartedAt)
		for _, m := range i.Mounts {
			if m.Type == "bind" {
				ct.Mounts = append(ct.Mounts, m.Source)
			}
		}
		out = append(out, ct)
	}
	return out, nil
}

func (c *CLI) Restart(ctx context.Context, id string) error {
	_, err := c.run(ctx, 2*time.Minute, "restart", id)
	return err
}

func (c *CLI) Signal(ctx context.Context, id, sig string) error {
	_, err := c.run(ctx, 30*time.Second, "kill", "-s", sig, id)
	return err
}

func (c *CLI) Exec(ctx context.Context, id string, args ...string) (int, []byte, error) {
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, c.bin(), append([]string{"exec", id}, args...)...)
	out, err := cmd.CombinedOutput()
	if err != nil {
		if ee, ok := err.(*exec.ExitError); ok {
			return ee.ExitCode(), out, nil
		}
		return -1, out, err
	}
	return 0, out, nil
}

func (c *CLI) Remove(ctx context.Context, id string) error {
	_, err := c.run(ctx, 2*time.Minute, "rm", "-f", id)
	return err
}

func (c *CLI) Version(ctx context.Context) string {
	b, err := c.run(ctx, 15*time.Second, "version", "--format", "{{.Server.Version}}")
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(b))
}

func (c *CLI) Raw(ctx context.Context, args ...string) ([]byte, error) {
	ctx, cancel := context.WithTimeout(ctx, time.Minute)
	defer cancel()
	return exec.CommandContext(ctx, c.bin(), args...).CombinedOutput()
}

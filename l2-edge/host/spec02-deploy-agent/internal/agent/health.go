package agent

import (
	"bufio"
	"context"
	"encoding/json"
	"math"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/dockerx"
	"github.com/myiot/iiot-agent/internal/state"
	"github.com/myiot/iiot-agent/internal/version"
)

// HostMetrics 는 /run/iiot/host-metrics.json 이다 (스펙 00 §9, 계약 라이브러리 payload.HostMetrics 와 같은 모양).
type HostMetrics struct {
	Ts            int64              `json:"ts"`
	CPUPct        float64            `json:"cpuPct"`
	MemPct        float64            `json:"memPct"`
	Disk          DiskMetrics        `json:"disk"`
	ClockOffsetMs int64              `json:"clockOffsetMs"`
	DockerVer     string             `json:"dockerVer"`
	DeployRev     string             `json:"deployRev"`
	ConfigRev     string             `json:"configRev"`
	CertDaysLeft  int                `json:"certDaysLeft"`
	Unhealthy     int                `json:"unhealthy"`
	Restarts      int                `json:"restarts"`
	Containers    []ContainerMetrics `json:"containers"`
	// 계약 1.1 (INTERFACES §2, SysMetrics): C05 가 _sys/last_local_op, _sys/deployer_ver, _sys/image_ver 로 올린다.
	LastLocalOp string `json:"lastLocalOp,omitempty"`
	DeployerVer string `json:"deployerVer"`
	ImageVer    string `json:"imageVer,omitempty"`
}

type DiskMetrics struct {
	RootPct   float64 `json:"rootPct"`
	BufferPct float64 `json:"bufferPct"`
}

type ContainerMetrics struct {
	Name     string `json:"name"`
	State    string `json:"state"`
	Health   string `json:"health"`
	Restarts int    `json:"restarts"`
}

func round1(f float64) float64 { return math.Round(f*10) / 10 }

func readCPU() (total, idle uint64) {
	f, err := os.Open("/proc/stat")
	if err != nil {
		return 0, 0
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	if !sc.Scan() {
		return 0, 0
	}
	fs := strings.Fields(sc.Text())
	for i, v := range fs[1:] {
		n, _ := strconv.ParseUint(v, 10, 64)
		total += n
		if i == 3 || i == 4 { // idle, iowait
			idle += n
		}
	}
	return total, idle
}

func (a *Agent) cpuPct() float64 {
	a.mu.Lock()
	prev := a.cpuPrev
	a.mu.Unlock()
	if prev[0] == 0 {
		t, i := readCPU()
		prev = [2]uint64{t, i}
		time.Sleep(200 * time.Millisecond)
	}
	t, i := readCPU()
	a.mu.Lock()
	a.cpuPrev = [2]uint64{t, i}
	a.mu.Unlock()
	if t <= prev[0] {
		return 0
	}
	dt, di := float64(t-prev[0]), float64(i-prev[1])
	return round1((dt - di) / dt * 100)
}

func memPct() float64 {
	b, err := os.ReadFile("/proc/meminfo")
	if err != nil {
		return 0
	}
	var total, avail float64
	for _, l := range strings.Split(string(b), "\n") {
		fs := strings.Fields(l)
		if len(fs) < 2 {
			continue
		}
		v, _ := strconv.ParseFloat(fs[1], 64)
		switch fs[0] {
		case "MemTotal:":
			total = v
		case "MemAvailable:":
			avail = v
		}
	}
	if total == 0 {
		return 0
	}
	return round1((total - avail) / total * 100)
}

func diskPct(path string) float64 {
	var s syscall.Statfs_t
	if err := syscall.Statfs(path, &s); err != nil || s.Blocks == 0 {
		return 0
	}
	used := float64(s.Blocks - s.Bfree)
	return round1(used / (used + float64(s.Bavail)) * 100)
}

// clockOffsetMs 는 chrony 가 있으면 시스템 시각 오차를 읽는다. 없으면 0.
func clockOffsetMs(ctx context.Context) int64 {
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, "chronyc", "-c", "tracking").Output()
	if err != nil {
		return 0
	}
	fs := strings.Split(strings.TrimSpace(string(out)), ",")
	if len(fs) < 5 {
		return 0
	}
	sec, err := strconv.ParseFloat(fs[4], 64)
	if err != nil {
		return 0
	}
	return int64(math.Round(sec * 1000))
}

// Metrics 는 지표를 모은다.
func (a *Agent) Metrics(ctx context.Context, st *state.State, cs []dockerx.Container) HostMetrics {
	m := HostMetrics{Ts: a.Now().UnixMilli(), CPUPct: a.cpuPct(), MemPct: memPct(),
		Disk:          DiskMetrics{RootPct: diskPct(a.P.Root), BufferPct: diskPct(a.P.BufferDir())},
		ClockOffsetMs: clockOffsetMs(ctx), DockerVer: a.Docker.Version(ctx),
		DeployRev: st.DeployRev, ConfigRev: st.ConfigRev, Containers: []ContainerMetrics{},
		LastLocalOp: a.LastLocalOp(), DeployerVer: version.Version, ImageVer: a.imageVer()}
	if cert, err := a.LoadCert(); err == nil {
		m.CertDaysLeft = a.certDaysLeft(cert)
	}
	for _, c := range cs {
		r := c.Restarts + st.AgentRestarts[c.Service]
		if c.Health == "unhealthy" {
			m.Unhealthy++
		}
		m.Restarts += r
		m.Containers = append(m.Containers, ContainerMetrics{Name: c.Service, State: c.State, Health: c.Health, Restarts: r})
	}
	return m
}

// imageVer 는 골든 이미지 버전 파일 /etc/iiot/image-release 의 첫 줄이다 (B14 (1)).
func (a *Agent) imageVer() string {
	b, err := os.ReadFile(a.P.ImageRelease())
	if err != nil {
		return ""
	}
	return strings.TrimSpace(strings.SplitN(string(b), "\n", 2)[0])
}

func (a *Agent) writeMetrics(m HostMetrics) error {
	b, err := json.Marshal(m)
	if err != nil {
		return err
	}
	// 임시 파일에 쓴 뒤 이름을 바꾼다 (스펙 02 §6.5 MUST)
	return config.WriteFileAtomic(a.P.MetricsFile(), append(b, '\n'), 0o644)
}

// HealthTick 은 스펙 02 §6.5 의 1회다: unhealthy 2회 연속이면 재시작 (스펙은 3회. README 6장), 지표 파일 기록, RUNNING↔DEGRADED.
func (a *Agent) HealthTick(ctx context.Context) error {
	cs, cerr := a.Docker.Containers(ctx)
	if cerr != nil {
		a.logf("컨테이너 상태를 읽지 못했다: %v", cerr)
	}
	// 동기화가 진행 중이면 재시작과 상태 변경은 건너뛰고 지표만 쓴다
	unlock, lerr := a.lock(false)
	st, err := a.loadState()
	if err != nil {
		if lerr == nil {
			unlock()
		}
		return err
	}
	if lerr == nil {
		defer unlock()
		changed := false
		var reasons []string
		seen := map[string]bool{}
		for _, c := range cs {
			seen[c.Service] = true
			if c.Health == "unhealthy" {
				a.unhealthy[c.Service]++
				reasons = append(reasons, c.Service+" unhealthy")
				if a.unhealthy[c.Service] >= unhealthyRestart {
					a.logf("%s 가 %d회 연속 unhealthy: 재시작한다", c.Service, a.unhealthy[c.Service])
					if err := a.Docker.Restart(ctx, c.ID); err != nil {
						a.logf("%s 재시작 실패: %v", c.Service, err)
					} else {
						if st.AgentRestarts == nil {
							st.AgentRestarts = map[string]int{}
						}
						st.AgentRestarts[c.Service]++
						changed = true
					}
					a.unhealthy[c.Service] = 0
				}
			} else {
				a.unhealthy[c.Service] = 0
				if c.State != "running" {
					reasons = append(reasons, c.Service+" "+c.State)
				}
			}
		}
		for s := range a.unhealthy {
			if !seen[s] {
				delete(a.unhealthy, s)
			}
		}
		if cert, err := a.LoadCert(); err == nil && a.certDaysLeft(cert) <= 7 {
			reasons = append(reasons, "certificate expires within 7 days")
		}
		if cerr != nil {
			reasons = append(reasons, "docker unavailable")
		}
		switch {
		case st.State == state.Running && len(reasons) > 0:
			st.To(state.Degraded)
			st.DegradedReasons = reasons
			changed = true
			a.logf("상태: DEGRADED (%s)", strings.Join(reasons, ", "))
		case st.State == state.Degraded && len(reasons) == 0:
			st.To(state.Running)
			st.DegradedReasons = nil
			changed = true
			a.logf("상태: RUNNING")
		case st.State == state.Degraded && strings.Join(reasons, ",") != strings.Join(st.DegradedReasons, ","):
			st.DegradedReasons = reasons
			changed = true
		}
		if changed {
			a.saveState(st)
		}
	}
	return a.writeMetrics(a.Metrics(ctx, st, cs))
}

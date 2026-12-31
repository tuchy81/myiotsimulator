package agent

import (
	"context"
	"crypto/ecdsa"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"gopkg.in/yaml.v3"

	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/dockerx"
	"github.com/myiot/iiot-agent/internal/edgeconfig"
	"github.com/myiot/iiot-agent/internal/oci"
	"github.com/myiot/iiot-agent/internal/paths"
	"github.com/myiot/iiot-agent/internal/policy"
	"github.com/myiot/iiot-agent/internal/render"
	"github.com/myiot/iiot-agent/internal/state"
	"github.com/myiot/iiot-agent/internal/version"
)

// BundleMeta 는 bundle.yaml 이다 (CONVENTIONS §8, 공통 번들 3.x 는 INTERFACES-v2.3 §2. 3.1.0 부터 로컬 버스 계정 파일이 번들에 없다).
type BundleMeta struct {
	APIVersion      string         `yaml:"apiVersion"`
	Kind            string         `yaml:"kind"`
	Version         string         `yaml:"version"`
	ContractVer     string         `yaml:"contractVer"`
	MinAgentVer     string         `yaml:"minAgentVer"`
	Services        []string       `yaml:"services"`
	CollectorHost   *CollectorHost `yaml:"collectorHost"`
	Cmd             *CmdMeta       `yaml:"cmd"`
	DriverTemplate  string         `yaml:"driverTemplate"`
	CmdLinkTemplate string         `yaml:"cmdLinkTemplate"`
}

// CmdMeta 는 번들의 cmd(C04) 버전이다. 명령 링크 minCmdVer 검사에 쓴다 (이미지는 compose.yaml 의 cmd 서비스).
type CmdMeta struct {
	Version string `yaml:"version"`
}

// 계약 2.0 (B16, D-1a): 이 에이전트가 받는 번들. N-1 지원은 이번 전환에 한해 없다.
const (
	BundleAPIVersion = "iiot/v2"
	ContractVersion  = "2.0"
)

// CollectorHost 는 공통 번들이 고정한 수집 호스트 이미지다 (B05).
type CollectorHost struct {
	Image   string `yaml:"image"`
	Version string `yaml:"version"`
}

// 동기화 진행 단계 (B14 (9) 진행 표시).
const (
	StepConfig  = "설정 수신"
	StepSign    = "서명"
	StepBundle  = "번들"
	StepDrivers = "드라이버"
	StepLinks   = "명령 링크"
	StepPolicy  = "정책"
	StepRender  = "렌더링"
	StepPull    = "이미지 받기"
	StepUp      = "기동"
	StepGate    = "헬스 게이트"
)

// SyncSteps 는 진행 단계 순서다.
var SyncSteps = []string{StepConfig, StepSign, StepBundle, StepDrivers, StepLinks, StepPolicy, StepRender, StepPull, StepUp, StepGate}

// SyncOpts 는 동기화 1회의 선택이다 (B14 (9)).
type SyncOpts struct {
	Trigger     string        // auto | manual
	Check       bool          // 받아서 검증만 하고 바뀔 것을 보여 준다. 적용하지 않는다
	RetryFailed bool          // 실패·거부로 기록된 조합도 다시 시도
	MinGap      time.Duration // >0 이면 잠금을 잡은 뒤 마지막 동기화가 이 시간 안에 끝났으면 건너뛴다 (데몬)
}

// SyncResult 는 동기화 결과다.
type SyncResult struct {
	Skipped bool
	Changed bool
	Change  Change
}

// Change 는 현재 조합과 새 조합의 차이다 (변경 요약).
type Change struct {
	From, To        state.Pair
	BundleFrom      string   `json:"bundleFrom,omitempty"`
	BundleTo        string   `json:"bundleTo,omitempty"`
	ProfilesAdded   []string `json:"profilesAdded,omitempty"`
	ProfilesRemoved []string `json:"profilesRemoved,omitempty"`
	DriversAdded    []string `json:"driversAdded,omitempty"`
	DriversRemoved  []string `json:"driversRemoved,omitempty"`
	DriversUpdated  []string `json:"driversUpdated,omitempty"`
	CmdLinksAdded   []string `json:"cmdLinksAdded,omitempty"`
	CmdLinksRemoved []string `json:"cmdLinksRemoved,omitempty"`
	CmdLinksUpdated []string `json:"cmdLinksUpdated,omitempty"`
	Devices         []string `json:"devices,omitempty"`
	Recreate        []string `json:"recreate,omitempty"`
}

func (c Change) Empty() bool { return c.From == c.To }

// Text 는 사람이 읽는 변경 요약이다.
func (c Change) Text() string {
	if c.Empty() {
		return "변경 없음\n"
	}
	var b strings.Builder
	f := func(k string, v []string) {
		if len(v) > 0 {
			fmt.Fprintf(&b, "  %-14s %s\n", k, strings.Join(v, ", "))
		}
	}
	if c.From.DeployRev != c.To.DeployRev {
		fmt.Fprintf(&b, "  %-14s %s → %s\n", "공통 번들", label(c.BundleFrom, c.From.DeployRev), label(c.BundleTo, c.To.DeployRev))
	}
	if c.From.ConfigRev != c.To.ConfigRev {
		fmt.Fprintf(&b, "  %-14s %s → %s\n", "엣지 설정", short12(c.From.ConfigRev), short12(c.To.ConfigRev))
	}
	f("프로파일 추가", c.ProfilesAdded)
	f("프로파일 제거", c.ProfilesRemoved)
	f("드라이버 추가", c.DriversAdded)
	f("드라이버 제거", c.DriversRemoved)
	f("드라이버 갱신", c.DriversUpdated)
	f("명령 링크 추가", c.CmdLinksAdded)
	f("명령 링크 제거", c.CmdLinksRemoved)
	f("명령 링크 갱신", c.CmdLinksUpdated)
	f("바뀐 장치", c.Devices)
	f("다시 만들 서비스", c.Recreate)
	return b.String()
}

func label(ver, digest string) string {
	if digest == "" {
		return "(없음)"
	}
	if ver != "" {
		return ver + " (" + short12(digest) + ")"
	}
	return short12(digest)
}

// short12 는 "sha256:" 뒤 7자 (ui 표기).
func short12(d string) string {
	d = strings.TrimPrefix(d, "sha256:")
	if len(d) > 7 {
		return d[:7]
	}
	if d == "" {
		return "-"
	}
	return d
}

// Sync 는 스펙 02 §6.2 의 동기화 1회다 (데몬·enroll 이 부른다).
func (a *Agent) Sync(ctx context.Context) error {
	_, err := a.SyncWith(ctx, SyncOpts{Trigger: "auto"})
	return err
}

func cloneState(st *state.State) *state.State {
	b, _ := json.Marshal(st)
	var c state.State
	json.Unmarshal(b, &c)
	return &c
}

// SyncWith 는 선택을 받아 동기화한다. Check 면 상태를 바꾸지 않는다.
func (a *Agent) SyncWith(ctx context.Context, o SyncOpts) (*SyncResult, error) {
	res := &SyncResult{}
	if o.Trigger == "" {
		o.Trigger = "auto"
	}
	cfg, err := a.loadConfig()
	if err != nil {
		return res, exitErr(ExitBundle, "등록되지 않았다 (enroll 먼저): %v", err)
	}
	cert, err := a.LoadCert()
	if err != nil {
		return res, exitErr(ExitBundle, "엣지 인증서가 없다 (enroll 먼저)")
	}
	unlock, err := a.lock(true)
	if err != nil {
		return res, err
	}
	defer unlock()
	st, err := a.loadState()
	if err != nil {
		return res, exitErr(ExitBundle, "%v", err)
	}
	if o.MinGap > 0 && st.LastSyncEndTs > 0 && a.Now().Sub(time.UnixMilli(st.LastSyncEndTs)) < o.MinGap {
		// 기다리는 동안 수동 동기화가 끝났다: 다음 자동 동기화는 그 시점 + 간격 (B14 (9))
		res.Skipped = true
		return res, nil
	}
	reg, err := a.registry(cfg)
	if err != nil {
		return res, exitErr(ExitBundle, "%v", err)
	}
	if o.Check {
		return a.syncCheck(ctx, cfg, cert.Subject.CommonName, st, reg, o)
	}
	defer a.saveState(st)
	began := a.Now()

	a.recoverInterrupted(st)
	if st.State == state.Unenrolled {
		st.State = state.Enrolled
	}
	st.LastSyncTs = a.Now().UnixMilli()
	cand, fetchErr := a.resolve(ctx, cfg, cert.Subject.CommonName, st, reg, o, false)
	if fetchErr != nil {
		st.LastSyncError = fetchErr.Error()
		a.logf("동기화: %v", fetchErr)
	} else {
		st.LastSyncError = ""
	}
	res.Change = a.diff(st.Pair, cand)

	var applyErr error
	result := "no_change"
	switch {
	case cand.Empty():
		// 적용할 것이 아직 없다 (첫 등록에서 번들을 받지 못함)
		if st.State == state.Syncing {
			a.finish(st, state.Enrolled)
		}
	case cand == st.Pair || oci.IsUnreachable(fetchErr):
		// 그대로이거나 레지스트리에 닿지 않는다: 현재 릴리스로 어긋남만 바로잡는다 (§6.2-3, 4)
		res.Change = a.diff(st.Pair, st.Pair)
		applyErr = a.reconcile(ctx, cfg, st)
	default:
		res.Changed = true
		if t := res.Change.Text(); t != "" {
			a.logf("변경 요약:\n%s", strings.TrimRight(t, "\n"))
		}
		applyErr = a.apply(ctx, cfg, st, cand)
		result = "ok"
		if applyErr != nil {
			result = "failed"
			if st.LastApply != nil && st.LastApply.Result != "ok" {
				result = st.LastApply.Result
			}
		}
	}
	if st.InvalidConfig != "" && (st.State == state.Running || st.State == state.Degraded || st.State == state.Syncing) {
		a.finish(st, state.ConfigInvalid)
	}
	if st.InvalidConfig == "" && st.State == state.ConfigInvalid {
		a.finish(st, state.Running)
	}
	if st.State == state.Syncing { // 안전망: SYNCING 으로 끝나지 않는다
		st.Recover()
	}
	if fetchErr != nil && result == "no_change" {
		result = "failed"
	}
	summary := ""
	if err := firstErr(applyErr, fetchErr); err != nil {
		summary = err.Error()
	} else if res.Changed {
		summary = strings.TrimSpace(strings.ReplaceAll(res.Change.Text(), "\n", "; "))
	}
	if len(summary) > 300 {
		summary = summary[:300]
	}
	st.LastSyncEndTs = a.Now().UnixMilli()
	st.AddSync(state.SyncRecord{Ts: began.UnixMilli(), EndTs: st.LastSyncEndTs, Trigger: o.Trigger, Result: result, Summary: summary, Pair: st.Pair})
	if applyErr != nil {
		return res, applyErr
	}
	if fetchErr != nil {
		return res, &ExitError{Code: ExitBundle, Err: fetchErr}
	}
	return res, nil
}

func firstErr(errs ...error) error {
	for _, e := range errs {
		if e != nil {
			return e
		}
	}
	return nil
}

// syncCheck 는 sync --check 다: 받아서 검증하고 바뀔 것만 알려 준다. 상태·컨테이너는 바꾸지 않는다 (S2-32).
// 검증을 통과한 아티팩트는 디스크(releases, drivers)에 풀어 두지만 current 링크와 컨테이너는 건드리지 않는다.
func (a *Agent) syncCheck(ctx context.Context, cfg *config.Agent, certCN string, st *state.State, reg *oci.Client, o SyncOpts) (*SyncResult, error) {
	res := &SyncResult{}
	cp := cloneState(st)
	cp.Recover()
	cand, err := a.resolve(ctx, cfg, certCN, cp, reg, o, true)
	if !cand.Empty() && cand != st.Pair && !oci.IsUnreachable(err) {
		res.Changed = true
		res.Change = a.diff(st.Pair, cand)
	} else {
		res.Change = a.diff(st.Pair, st.Pair)
	}
	if err != nil {
		return res, &ExitError{Code: ExitBundle, Err: err}
	}
	return res, nil
}

// diff 는 변경 요약을 만든다. 디스크에 있는 엣지 설정·번들·드라이버 팩으로 계산한다.
func (a *Agent) diff(from, to state.Pair) Change {
	c := Change{From: from, To: to}
	if from == to || to.Empty() {
		c.To = from
		return c
	}
	if m, err := a.bundleMeta(from.DeployRev); err == nil {
		c.BundleFrom = m.Version
	}
	if m, err := a.bundleMeta(to.DeployRev); err == nil {
		c.BundleTo = m.Version
	}
	var ecFrom, ecTo *edgeconfig.EdgeConfig
	if from.ConfigRev != "" {
		ecFrom, _ = a.loadEdgeConfig(from.ConfigRev)
	}
	ecTo, _ = a.loadEdgeConfig(to.ConfigRev)
	recreate := map[string]bool{}
	if ecTo != nil {
		var oldP []string
		if ecFrom != nil {
			oldP = ecFrom.Profiles
		}
		c.ProfilesAdded, c.ProfilesRemoved = setDiff(oldP, ecTo.Profiles)
		for _, d := range deviceDiff(ecFrom, ecTo) {
			c.Devices = append(c.Devices, d.id)
			for _, cn := range d.connectors {
				recreate[driverService(cn)] = true
			}
		}
	}
	fm, tm := from.Drivers.Map(), to.Drivers.Map()
	for n, d := range tm {
		od, ok := fm[n]
		switch {
		case !ok:
			c.DriversAdded = append(c.DriversAdded, n+"@"+a.driverVersion(n, d))
			recreate[driverService(n)] = true
		case od != d:
			c.DriversUpdated = append(c.DriversUpdated, n+" "+a.driverVersion(n, od)+"→"+a.driverVersion(n, d))
			recreate[driverService(n)] = true
		}
	}
	for n := range fm {
		if _, ok := tm[n]; !ok {
			c.DriversRemoved = append(c.DriversRemoved, n)
		}
	}
	fl, tl := from.CmdLinks.Map(), to.CmdLinks.Map()
	for n, d := range tl {
		od, ok := fl[n]
		switch {
		case !ok:
			c.CmdLinksAdded = append(c.CmdLinksAdded, n+"@"+a.cmdLinkVersion(n, d))
			recreate["cmd"] = true
		case od != d:
			c.CmdLinksUpdated = append(c.CmdLinksUpdated, n+" "+a.cmdLinkVersion(n, od)+"→"+a.cmdLinkVersion(n, d))
			recreate["cmd"] = true
		}
	}
	for n := range fl {
		if _, ok := tl[n]; !ok {
			c.CmdLinksRemoved = append(c.CmdLinksRemoved, n)
			recreate["cmd"] = true
		}
	}
	if from.DeployRev != to.DeployRev {
		recreate = map[string]bool{"(번들의 바뀐 서비스 전부)": true}
	}
	for s := range recreate {
		c.Recreate = append(c.Recreate, s)
	}
	sort.Strings(c.DriversAdded)
	sort.Strings(c.DriversRemoved)
	sort.Strings(c.DriversUpdated)
	sort.Strings(c.CmdLinksAdded)
	sort.Strings(c.CmdLinksRemoved)
	sort.Strings(c.CmdLinksUpdated)
	sort.Strings(c.Recreate)
	return c
}

func driverService(name string) string { return "collector-" + name }

func setDiff(old, new []string) (added, removed []string) {
	o, n := map[string]bool{}, map[string]bool{}
	for _, x := range old {
		o[x] = true
	}
	for _, x := range new {
		n[x] = true
		if !o[x] {
			added = append(added, x)
		}
	}
	for _, x := range old {
		if !n[x] {
			removed = append(removed, x)
		}
	}
	return
}

type devChange struct {
	id         string
	connectors []string
}

func deviceDiff(from, to *edgeconfig.EdgeConfig) []devChange {
	enc := func(c *edgeconfig.EdgeConfig) map[string][2]string {
		out := map[string][2]string{}
		if c == nil {
			return out
		}
		files, _ := render.Connectors(c)
		for _, d := range c.Devices {
			out[d.DeviceID] = [2]string{d.Connector, string(files[d.DeviceID+".yaml"])}
		}
		return out
	}
	o, n := enc(from), enc(to)
	var out []devChange
	for id, v := range n {
		if ov, ok := o[id]; !ok || ov[1] != v[1] {
			dc := devChange{id: id, connectors: []string{v[0]}}
			if ok && ov[0] != v[0] {
				dc.connectors = append(dc.connectors, ov[0])
			}
			out = append(out, dc)
		}
	}
	for id, v := range o {
		if _, ok := n[id]; !ok {
			out = append(out, devChange{id: id, connectors: []string{v[0]}})
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].id < out[j].id })
	return out
}

// finish 는 전이 표를 지키며 목표 상태로 간다 (필요하면 SYNCING 을 거친다).
func (a *Agent) finish(st *state.State, to state.Name) {
	if st.State == to {
		return
	}
	if st.To(to) != nil {
		prev := st.State
		st.State = state.Syncing
		st.PrevState = prev
		if err := st.To(to); err != nil {
			a.logf("상태 전이 오류: %v", err)
			st.State = to
		}
	}
	a.logf("상태: %s", st.State)
}

// recoverInterrupted 는 적용 도중 끊긴 흔적(Pending)을 치운다. 링크를 적용 완료된 릴리스로 되돌리고
// 반쯤 만든 릴리스 디렉터리를 지워 1단계부터 다시 하게 한다 (스펙 02 §6.3).
func (a *Agent) recoverInterrupted(st *state.State) {
	if st.Recover() {
		a.logf("이전 적용이 끝나지 않았다. 상태를 %s 로 되돌린다", st.State)
	}
	if st.Pending == nil {
		return
	}
	a.logf("끝나지 않은 적용 %s 을 처음부터 다시 한다", short(st.Pending.DeployRev))
	if err := a.pointCurrent(st.DeployRev); err != nil {
		a.logf("current 링크 복구 실패: %v", err)
	}
	if st.Pending.DeployRev != st.DeployRev && paths.ValidDigest(st.Pending.DeployRev) {
		os.RemoveAll(a.P.ReleaseDir(st.Pending.DeployRev))
	}
	st.Pending = nil
	st.RetryCount++
}

func short(d string) string {
	if len(d) > 19 {
		return d[:19]
	}
	return d
}

type configInvalidError struct{ msg string }

func (e *configInvalidError) Error() string { return "edge config invalid: " + e.msg }

// resolve 는 레지스트리를 보고 적용할 조합을 정한다. 새 것을 받으면 서명·검증을 끝내고 디스크에 둔다.
// 오류가 있어도 돌려주는 조합은 항상 적용해도 되는 것이다 (검증에 실패한 쪽은 현재 값을 유지).
// dry 면 상태 파일에 쓰지 않는다 (sync --check).
func (a *Agent) resolve(ctx context.Context, cfg *config.Agent, certCN string, st *state.State, reg *oci.Client, o SyncOpts, dry bool) (state.Pair, error) {
	cand := st.Pair
	var cfgErr, bundleErr error
	pubs, err := oci.LoadPublicKeys(a.P.CosignPub())
	if err != nil {
		a.progress(StepSign, "fail", "cosign.pub")
		return cand, fmt.Errorf("cosign 공개키를 읽을 수 없다: %v", err)
	}
	markSyncing := func() {
		if dry {
			return
		}
		if st.State != state.Syncing {
			a.finish(st, state.Syncing)
			a.saveState(st)
		}
	}

	// 1. 엣지 설정 번들
	a.progress(StepConfig, "start", "")
	cfgRepo := oci.ConfigRepo(cfg.EdgeNodeID)
	cfgDigest, err := reg.Resolve(ctx, oci.Ref{Registry: cfg.Registry, Repo: cfgRepo, Tag: oci.ConfigTag})
	switch {
	case oci.IsUnreachable(err):
		a.progress(StepConfig, "fail", "레지스트리에 닿지 않음")
		return cand, err
	case err != nil:
		cfgErr = fmt.Errorf("edge config %s: %v", cfgRepo, err)
	case cfgDigest == st.ConfigRev:
		st.InvalidConfig, st.InvalidConfigReason = "", ""
		a.progress(StepConfig, "ok", "변경 없음 "+short12(cfgDigest))
		a.progress(StepSign, "ok", "")
	case cfgDigest == st.InvalidConfig && !o.RetryFailed:
		cfgErr = &configInvalidError{st.InvalidConfigReason}
	default:
		markSyncing()
		a.progress(StepConfig, "ok", "새 설정 "+short12(cfgDigest))
		err := a.fetchConfig(ctx, reg, cfg, certCN, cfgRepo, cfgDigest, pubs)
		if oci.IsUnreachable(err) {
			return cand, err
		}
		if err != nil {
			// 현재 설정을 유지하고 CONFIG_INVALID 로 보고한다 (스펙 00 §8.2)
			st.InvalidConfig, st.InvalidConfigReason = cfgDigest, err.Error()
			cfgErr = &configInvalidError{err.Error()}
			a.logf("엣지 설정 %s 거부: %v", short(cfgDigest), err)
			a.progress(StepSign, "fail", err.Error())
		} else {
			st.InvalidConfig, st.InvalidConfigReason = "", ""
			cand.ConfigRev = cfgDigest
			a.progress(StepSign, "ok", "엣지 설정 서명·검증 통과")
		}
	}
	if cfgErr != nil && cand.ConfigRev == st.ConfigRev {
		a.progress(StepConfig, "fail", cfgErr.Error())
	}
	if cand.ConfigRev == "" {
		if cfgErr == nil {
			cfgErr = errors.New("edge config not available")
		}
		return cand, cfgErr
	}
	ec, err := a.loadEdgeConfig(cand.ConfigRev)
	if err != nil {
		return st.Pair, err
	}

	// 2. 공통 배포 번들
	bDigest, err := reg.Resolve(ctx, oci.Ref{Registry: cfg.Registry, Repo: oci.BundleRepo, Tag: ec.Ring})
	switch {
	case oci.IsUnreachable(err):
		a.progress(StepBundle, "fail", "레지스트리에 닿지 않음")
		return st.Pair, err
	case err != nil:
		bundleErr = fmt.Errorf("bundle %s:%s: %v", oci.BundleRepo, ec.Ring, err)
	case bDigest == st.DeployRev:
		a.progress(StepBundle, "ok", "변경 없음 "+short12(bDigest))
	case st.Rejected[bDigest] != "" && !o.RetryFailed:
		bundleErr = fmt.Errorf("bundle %s rejected: %s", short(bDigest), st.Rejected[bDigest])
	case st.IsFailed(state.Pair{DeployRev: bDigest, ConfigRev: cand.ConfigRev}) && !o.RetryFailed:
		// 같은 다이제스트는 다시 시도하지 않는다 (스펙 02 §6.3-6)
		bundleErr = fmt.Errorf("bundle %s failed the health gate before; not retried", short(bDigest))
	default:
		markSyncing()
		err := a.fetchBundle(ctx, reg, cfg, bDigest, pubs)
		if oci.IsUnreachable(err) {
			return st.Pair, err
		}
		if err != nil {
			if !dry || !paths.ValidDigest(bDigest) {
				st.Reject(bDigest, err.Error())
			}
			bundleErr = fmt.Errorf("bundle %s rejected: %v", short(bDigest), err)
			a.logf("번들 %s 거부: %v", short(bDigest), err)
		} else {
			cand.DeployRev = bDigest
			a.progress(StepBundle, "ok", "새 번들 "+short12(bDigest))
		}
	}
	if bundleErr != nil {
		a.progress(StepBundle, "fail", bundleErr.Error())
	}
	if cand.DeployRev == "" {
		return cand, firstErr(bundleErr, cfgErr)
	}

	// 3. 드라이버 팩 (B05 (5) 1–4)
	drivers, drvWarn, drvErr := a.resolveDrivers(ctx, reg, cfg, st, ec, cand.DeployRev, o, dry, markSyncing)
	if oci.IsUnreachable(drvErr) {
		return st.Pair, drvErr
	}
	if drvErr != nil {
		a.progress(StepDrivers, "fail", drvErr.Error())
		a.logf("드라이버: %v", drvErr)
		return st.Pair, drvErr
	}
	cand.Drivers = drivers
	if drvWarn != nil {
		a.progress(StepDrivers, "fail", drvWarn.Error())
	} else {
		a.progress(StepDrivers, "ok", strings.Join(drivers.Names(), ", "))
	}

	// 4. 명령 링크 팩 (B16-4)
	links, lnkWarn, lnkErr := a.resolveCmdLinks(ctx, reg, cfg, st, ec, cand.DeployRev, o, dry, markSyncing)
	if oci.IsUnreachable(lnkErr) {
		return st.Pair, lnkErr
	}
	if lnkErr != nil {
		a.progress(StepLinks, "fail", lnkErr.Error())
		a.logf("명령 링크: %v", lnkErr)
		return st.Pair, lnkErr
	}
	cand.CmdLinks = links
	if lnkWarn != nil {
		a.progress(StepLinks, "fail", lnkWarn.Error())
	} else {
		a.progress(StepLinks, "ok", strings.Join(links.Names(), ", "))
	}

	// 5. 팩 스키마로 엣지 설정 검사 (B16-2, D-4, S3-33): 콘솔을 우회해 게시된 설정도 여기서 막는다
	if errs := edgeconfig.Validate(ec, certCN, a.catalog(st, cand.Drivers, cand.CmdLinks)); len(errs) > 0 {
		err := &configInvalidError{"vs pack schemas: " + strings.Join(errs, "; ")}
		a.progress(StepPolicy, "fail", err.Error())
		a.logf("엣지 설정이 팩 스키마를 통과하지 못했다: %v", err)
		if cand.ConfigRev != st.ConfigRev && !dry {
			st.InvalidConfig, st.InvalidConfigReason = cand.ConfigRev, err.msg
		}
		return st.Pair, err
	}

	// 6. 합친 compose 에 R1–R13 (B05 (5) 6, B16-4)
	if err := a.checkMergedPolicy(cand); err != nil {
		a.progress(StepPolicy, "fail", err.Error())
		return st.Pair, err
	}
	a.progress(StepPolicy, "ok", "R1–R13, 팩 스키마")

	if cand != st.Pair && !cand.Empty() && st.IsFailed(cand) && !o.RetryFailed {
		if bundleErr == nil {
			bundleErr = fmt.Errorf("release %s with config %s failed before; not retried", short(cand.DeployRev), short(cand.ConfigRev))
		}
		return st.Pair, bundleErr
	}
	if o.RetryFailed && cand != st.Pair {
		// 다시 시도한다: 실패 기록에서 지운다
		var keep []string
		for _, k := range st.Failed {
			if k != cand.Key() {
				keep = append(keep, k)
			}
		}
		st.Failed = keep
	}
	return cand, firstErr(bundleErr, drvWarn, lnkWarn, cfgErr)
}

// fetchConfig: 서명 검증 → 받기 → 스키마 검증 → edgeNodeId = 인증서 CN 확인 → 저장.
func (a *Agent) fetchConfig(ctx context.Context, reg *oci.Client, cfg *config.Agent, certCN, repo, digest string, pubs []*ecdsa.PublicKey) error {
	if !paths.ValidDigest(digest) {
		return fmt.Errorf("bad digest %q", digest)
	}
	if err := oci.Verify(ctx, reg, cfg.Registry, repo, digest, pubs); err != nil {
		return err
	}
	data, err := oci.FetchArtifact(ctx, reg, cfg.Registry, repo, digest, oci.ArtifactConfig, oci.MediaConfigLayer, oci.MaxConfigBytes)
	if err != nil {
		return err
	}
	// 구조(iiot/v1·옛 필드·알 수 없는 필드) + 공통 검사. 팩 스키마 검사는 팩을 받은 뒤 (resolve 5단계)
	if errs := edgeconfig.Check(data, certCN, nil); len(errs) > 0 {
		return errors.New(strings.Join(errs, "; "))
	}
	if cfg.EdgeNodeID != certCN {
		return fmt.Errorf("agent.yaml edgeNodeId does not match certificate CN")
	}
	return config.WriteFileAtomic(a.P.EdgeConfigFile(digest), data, 0o644)
}

func (a *Agent) loadEdgeConfig(digest string) (*edgeconfig.EdgeConfig, error) {
	b, err := os.ReadFile(a.P.EdgeConfigFile(digest))
	if err != nil {
		return nil, fmt.Errorf("stored edge config %s: %v", short(digest), err)
	}
	return edgeconfig.Parse(b)
}

// fetchBundle: 서명 검증 → 받기 → (메모리에서) 정책 R1–R13, minAgentVer 확인 → /opt/iiot/releases/{digest} 에 푼다.
// 서명이나 정책에 실패한 번들은 디스크에 풀지 않는다 (스펙 02 §7).
func (a *Agent) fetchBundle(ctx context.Context, reg *oci.Client, cfg *config.Agent, digest string, pubs []*ecdsa.PublicKey) error {
	if !paths.ValidDigest(digest) {
		return fmt.Errorf("bad digest %q", digest)
	}
	if err := oci.Verify(ctx, reg, cfg.Registry, oci.BundleRepo, digest, pubs); err != nil {
		return err
	}
	a.progress(StepSign, "ok", "공통 번들 서명 통과")
	tgz, err := oci.FetchArtifact(ctx, reg, cfg.Registry, oci.BundleRepo, digest, oci.ArtifactBundle, oci.MediaBundleLayer, oci.MaxBundleBytes)
	if err != nil {
		return err
	}
	files, err := oci.ReadBundle(tgz)
	if err != nil {
		return err
	}
	compose := oci.FindFile(files, "compose.yaml")
	if compose == nil {
		return errors.New("bundle has no compose.yaml")
	}
	if v := policy.Check(compose); len(v) > 0 {
		return fmt.Errorf("policy violation: %s", strings.Join(v, "; "))
	}
	meta, err := parseBundleMeta(oci.FindFile(files, "bundle.yaml"))
	if err != nil {
		return err
	}
	// 계약 2.0 번들만 받는다 (B16 D-1a: 1.x 번들과 섞어 쓰지 않는다)
	if meta.ContractVer != ContractVersion || meta.APIVersion != BundleAPIVersion {
		return fmt.Errorf("bundle %s has contractVer %q (apiVersion %s); this agent %s accepts only contract %s bundles (apiVersion %s, common bundle >= 3.0.0)",
			meta.Version, meta.ContractVer, meta.APIVersion, version.Version, ContractVersion, BundleAPIVersion)
	}
	ok, err := version.Satisfies(meta.MinAgentVer)
	if err != nil {
		return fmt.Errorf("bundle.yaml minAgentVer: %v", err)
	}
	if !ok {
		return fmt.Errorf("bundle requires agent >= %s (this is %s)", meta.MinAgentVer, version.Version)
	}
	if meta.DriverTemplate != "" {
		if oci.FindFile(files, filepath.Clean(meta.DriverTemplate)) == nil {
			return fmt.Errorf("bundle.yaml driverTemplate %s not found in bundle", meta.DriverTemplate)
		}
		if meta.CollectorHost == nil || meta.CollectorHost.Image == "" || meta.CollectorHost.Version == "" {
			return errors.New("bundle.yaml collectorHost.image and version are required with driverTemplate")
		}
	}
	if meta.CmdLinkTemplate != "" {
		if oci.FindFile(files, filepath.Clean(meta.CmdLinkTemplate)) == nil {
			return fmt.Errorf("bundle.yaml cmdLinkTemplate %s not found in bundle", meta.CmdLinkTemplate)
		}
		if meta.Cmd == nil || meta.Cmd.Version == "" {
			return errors.New("bundle.yaml cmd.version is required with cmdLinkTemplate")
		}
	}
	dir := a.P.ReleaseDir(digest)
	tmp := dir + ".tmp"
	os.RemoveAll(tmp)
	if err := oci.WriteBundle(files, tmp); err != nil {
		os.RemoveAll(tmp)
		return err
	}
	os.RemoveAll(dir)
	return os.Rename(tmp, dir)
}

func parseBundleMeta(b []byte) (*BundleMeta, error) {
	if b == nil {
		return nil, errors.New("bundle has no bundle.yaml")
	}
	var m BundleMeta
	if err := yaml.Unmarshal(b, &m); err != nil {
		return nil, fmt.Errorf("bundle.yaml: %v", err)
	}
	if m.Kind != "EdgeBundle" || (m.APIVersion != BundleAPIVersion && m.APIVersion != "iiot/v1") {
		return nil, errors.New("bundle.yaml: apiVersion/kind must be " + BundleAPIVersion + " EdgeBundle")
	}
	return &m, nil
}

func (a *Agent) bundleMeta(digest string) (*BundleMeta, error) {
	if digest == "" {
		return nil, errors.New("no bundle")
	}
	b, err := os.ReadFile(filepath.Join(a.P.ReleaseDir(digest), "bundle.yaml"))
	if err != nil {
		return nil, err
	}
	return parseBundleMeta(b)
}

// renderResult 는 렌더링으로 바뀐 것이다. 재시작할 서비스를 고르는 데 쓴다.
type renderResult struct {
	Changes       []render.DeviceChange
	Localbus      render.LocalbusResult
	UplinkChanged bool
}

// renderRelease 는 릴리스 디렉터리에 render/ 를 만들고 신뢰 키를 맞춘다 (스펙 02 §6.4, 드라이버는 INTERFACES §1.3).
func (a *Agent) renderRelease(ctx context.Context, cfg *config.Agent, p state.Pair) (renderResult, error) {
	var rr renderResult
	dir := a.P.ReleaseDir(p.DeployRev)
	meta, err := a.bundleMeta(p.DeployRev)
	if err != nil {
		return rr, err
	}
	ec, err := a.loadEdgeConfig(p.ConfigRev)
	if err != nil {
		return rr, err
	}
	rr.Changes, err = render.RenderDetail(dir, render.Input{Registry: cfg.Registry, ContractVer: meta.ContractVer, Config: ec})
	if err != nil {
		return rr, err
	}
	if rr.UplinkChanged, err = render.Uplink(dir, ec); err != nil {
		return rr, err
	}
	rr.Localbus, err = a.renderDrivers(dir, meta, ec, p.Drivers)
	if err != nil {
		return rr, err
	}
	if err := a.renderCmd(dir, meta, p.CmdLinks); err != nil {
		return rr, err
	}
	if err := render.SyncTrust(filepath.Join(dir, "trust"), a.P.TrustDir()); err != nil {
		return rr, err
	}
	// 레지스트리 고정: 치환을 끝낸 이미지가 모두 agent.yaml 의 레지스트리를 가리켜야 한다 (스펙 02 §7)
	images, err := a.Docker.ComposeImages(ctx, dockerx.Project{Dir: dir})
	if err != nil {
		return rr, fmt.Errorf("compose config: %v", err)
	}
	for _, img := range images {
		if !strings.HasPrefix(img, cfg.Registry+"/") {
			return rr, &pinError{img}
		}
	}
	return rr, nil
}

type pinError struct{ image string }

func (e *pinError) Error() string { return "image " + e.image + " is not from the configured registry" }

// restartTargets 는 compose 가 다시 만들지 않았을 때 재시작할 서비스다:
// 커넥터 파일이 바뀐 장치의 수집 서비스, command 가 걸린 장치면 cmd.
// 로컬 버스 ACL·비밀번호 변경은 재시작이 아니라 SIGHUP 이다 (afterUp → reloadLocalbus, B16-7).
func restartTargets(rr renderResult) map[string]bool {
	t := map[string]bool{}
	for _, c := range rr.Changes {
		if c.OldConnector != "" {
			t[driverService(c.OldConnector)] = true
		}
		if c.NewConnector != "" {
			t[driverService(c.NewConnector)] = true
		}
		if c.Command {
			t["cmd"] = true
		}
	}
	if rr.UplinkChanged {
		t[UplinkService] = true // render/uplink.yaml (태그 그룹·subscribeCmd) 를 다시 읽게 한다
	}
	// 기본 계정 비밀번호가 다시 만들어졌다 (보관소 유실). 파일 하나를 붙인 컨테이너는 옛 파일을 보고 있다 → 그 서비스를 재시작
	for _, acct := range rr.Localbus.Rotated {
		if svc := localbusAccountService[acct]; svc != "" {
			t[svc] = true
		}
	}
	return t
}

// reconcile 은 현재 릴리스로 `up -d --wait --remove-orphans` 만 다시 실행한다.
func (a *Agent) reconcile(ctx context.Context, cfg *config.Agent, st *state.State) error {
	if st.Pair.Empty() {
		return nil
	}
	rr, err := a.renderRelease(ctx, cfg, st.Pair)
	if err != nil {
		a.logf("렌더링 실패 (현재 릴리스): %v", err)
	}
	if err := a.pointCurrent(st.DeployRev); err != nil {
		return exitErr(ExitApply, "current link: %v", err)
	}
	start := a.Now()
	a.ensureStatusDir()
	// 새 드라이버 계정은 수집 컨테이너가 헬스 게이트를 넘기 전에 로컬 버스에 있어야 한다.
	// SIGHUP 을 up 앞에서 보낸다 (up --wait 뒤에 보내면 새 collector 가 영영 접속하지 못해 헬스 게이트에서 롤백된다).
	if rr.Localbus.Changed {
		if err := a.reloadLocalbus(ctx, cfg, start, rr.Localbus.NewAccounts); err != nil {
			// 감사 B-02: 그냥 돌려주지 않고 실패를 기록한다 (되돌릴 조합이 없는 경로라 DEGRADED + 종료 21)
			a.logf("로컬 버스 재적재 실패 (현재 릴리스): %v", err)
			if st.State == state.Running {
				a.finish(st, state.Degraded)
			}
			st.DegradedReasons = []string{"localbus reload failed for current release"}
			return exitErr(ExitApply, "로컬 버스를 다시 읽히지 못했다: %v", err)
		}
	}
	if err := a.Docker.ComposeUp(ctx, a.project(), cfg.HealthGateSeconds); err != nil {
		a.logf("현재 릴리스 재적용 실패: %v", err)
		if st.State == state.Running {
			a.finish(st, state.Degraded)
		}
		st.DegradedReasons = []string{"compose up failed for current release"}
		return exitErr(ExitApply, "현재 릴리스를 올리지 못했다: %v", err)
	}
	if err := a.afterUp(ctx, cfg, start, false, rr); err != nil {
		a.logf("정리 실패: %v", err)
	}
	return nil
}

// apply 는 스펙 02 §6.3 이다. 실패하면 직전 조합으로 되돌린다.
// 드라이버만 헬스 게이트를 통과하지 못하면 그 드라이버만 직전 다이제스트로 되돌린다 (B05 (5) 7, S3-22).
//
// current 링크는 `up` 직전에 새 릴리스로 바꾼다. 번들 compose 가 /opt/iiot/current/... 를 마운트하므로
// 컨테이너를 만들 때 링크가 이미 새 릴리스를 가리켜야 하기 때문이다. 적용 결과(deployRev, configRev, drivers)는
// 성공한 뒤에만 state.json 에 적고, 실패하면 링크를 직전 릴리스로 되돌린다.
func (a *Agent) apply(ctx context.Context, cfg *config.Agent, st *state.State, cand state.Pair) error {
	old := st.Pair
	a.finish(st, state.Syncing)
	st.Pending = &cand
	a.saveState(st)
	a.logf("적용 시작: deployRev=%s configRev=%s drivers=%s", short(cand.DeployRev), short(cand.ConfigRev), cand.Drivers)

	fail := func(markFailed bool, code int, cause error) error {
		a.logf("적용 실패: %v", cause)
		if markFailed {
			st.MarkFailed(cand)
		}
		st.Pending = nil
		st.LastApply = &state.ApplyResult{Ts: a.Now().UnixMilli(), Pair: cand, Result: "failed", Message: cause.Error()}
		if old.Empty() {
			// 되돌릴 릴리스가 없다: 올리다 만 컨테이너를 내리고 ENROLLED 로 남는다
			if err := a.Docker.ComposeDown(ctx, a.project()); err != nil {
				a.logf("compose down: %v", err)
			}
			a.pointCurrent("")
			a.finish(st, state.Enrolled)
			return &ExitError{Code: code, Err: cause}
		}
		rbErr := a.activate(ctx, cfg, old, false)
		if !markFailed {
			// 헬스 게이트 전의 실패 (받기, 렌더링): 직전 상태 그대로다
			st.Recover()
			if rbErr != nil {
				a.logf("직전 릴리스 복구 실패: %v", rbErr)
			}
			return &ExitError{Code: code, Err: cause}
		}
		st.LastApply.Result = "rolled_back"
		a.finish(st, state.RolledBack)
		if rbErr != nil {
			a.logf("롤백 실패: %v", rbErr)
			st.DegradedReasons = []string{"rollback failed: " + rbErr.Error()}
			return exitErr(code, "적용 실패 (%v), 롤백도 실패 (%v)", cause, rbErr)
		}
		return exitErr(code, "적용 실패, 직전 릴리스로 되돌렸다: %v", cause)
	}

	rr, err := a.renderRelease(ctx, cfg, cand)
	if err != nil {
		a.progress(StepRender, "fail", err.Error())
		var pe *pinError
		if errors.As(err, &pe) {
			st.Reject(cand.DeployRev, err.Error())
		}
		return fail(false, ExitBundle, err)
	}
	a.progress(StepRender, "ok", "")
	if err := a.pointCurrent(cand.DeployRev); err != nil {
		return fail(false, ExitBundle, err)
	}
	start := a.Now()
	if err := a.Docker.ComposePull(ctx, a.project()); err != nil {
		a.progress(StepPull, "fail", err.Error())
		return fail(false, ExitBundle, fmt.Errorf("compose pull: %v", err))
	}
	a.progress(StepPull, "ok", "")
	a.progress(StepUp, "start", "")
	a.ensureStatusDir()
	// 새 드라이버 계정은 수집 컨테이너가 헬스 게이트를 넘기 전에 로컬 버스에 있어야 한다.
	// SIGHUP 을 up 앞에서 보낸다 (up --wait 뒤에 보내면 새 collector 가 영영 접속하지 못해 헬스 게이트에서 롤백된다).
	if rr.Localbus.Changed {
		if err := a.reloadLocalbus(ctx, cfg, start, rr.Localbus.NewAccounts); err != nil {
			// 감사 B-02: SIGHUP 도, 대체 재시작도 안 됐다. 헬스 게이트 실패와 같이 다룬다:
			// 실패 기록(lastApply, failed) 을 남기고 직전 조합으로 되돌린다 (ROLLED_BACK, 종료 21).
			a.progress(StepUp, "fail", err.Error())
			return fail(true, ExitApply, fmt.Errorf("localbus reload: %v", err))
		}
	}
	if err := a.Docker.ComposeUp(ctx, a.project(), cfg.HealthGateSeconds); err != nil {
		a.progress(StepUp, "fail", err.Error())
		if p, names, perr := a.packRollback(ctx, cfg, st, old, cand, start); p != nil {
			return a.finishPartial(cfg, st, old, *p, names, err)
		} else if perr != nil {
			a.logf("드라이버·명령 링크 단위 되돌리기 실패: %v", perr)
		}
		return fail(true, ExitApply, fmt.Errorf("health gate: %v", err))
	}
	a.progress(StepUp, "ok", "")
	if err := a.afterUp(ctx, cfg, start, cand.DeployRev != old.DeployRev, rr); err != nil {
		a.progress(StepGate, "fail", err.Error())
		return fail(true, ExitApply, fmt.Errorf("health gate: %v", err))
	}
	a.progress(StepGate, "ok", "")
	a.commit(cfg, st, old, cand, &state.ApplyResult{Ts: a.Now().UnixMilli(), Pair: cand, Result: "ok"})
	a.logf("적용 완료: deployRev=%s configRev=%s", short(cand.DeployRev), short(cand.ConfigRev))
	return nil
}

// commit 은 적용 성공을 기록한다.
func (a *Agent) commit(cfg *config.Agent, st *state.State, old, cand state.Pair, res *state.ApplyResult) {
	if !old.Empty() && old != cand {
		p := old
		st.Previous = &p
	}
	for n, d := range old.Drivers.Map() {
		if cand.Drivers.Get(n) != d {
			if st.PrevDrivers == nil {
				st.PrevDrivers = map[string]string{}
			}
			st.PrevDrivers[n] = d
		}
	}
	for n, d := range old.CmdLinks.Map() {
		if cand.CmdLinks.Get(n) != d {
			if st.PrevCmdLinks == nil {
				st.PrevCmdLinks = map[string]string{}
			}
			st.PrevCmdLinks[n] = d
		}
	}
	st.Pair = cand
	st.ClearAppliedFailures()
	if ec, err := a.loadEdgeConfig(cand.ConfigRev); err == nil {
		st.Ring = ec.Ring
	}
	st.Pending = nil
	st.DegradedReasons = nil
	st.LastApply = res
	a.finish(st, state.Running)
	a.saveState(st)
	a.prune(cfg, st)
}

// finishPartial 은 드라이버·명령 링크만 되돌린 적용을 기록한다. 나머지는 새 조합으로 돈다. 종료 코드 21.
func (a *Agent) finishPartial(cfg *config.Agent, st *state.State, old, applied state.Pair, names []string, cause error) error {
	msg := fmt.Sprintf("%s 가 헬스 게이트를 통과하지 못해 직전 버전으로 되돌렸다", strings.Join(names, ", "))
	a.logf("%s: %v", msg, cause)
	a.progress(StepGate, "fail", msg)
	a.commit(cfg, st, old, applied, &state.ApplyResult{Ts: a.Now().UnixMilli(), Pair: applied, Result: "partial", Message: msg})
	return exitErr(ExitApply, "%s (%v)", msg, cause)
}

// activate 는 이미 디스크에 있는 조합을 올린다 (롤백 경로). pull 은 하지 않는다.
func (a *Agent) activate(ctx context.Context, cfg *config.Agent, p state.Pair, restartAll bool) error {
	rr, err := a.renderRelease(ctx, cfg, p)
	if err != nil {
		return err
	}
	if err := a.pointCurrent(p.DeployRev); err != nil {
		return err
	}
	start := a.Now()
	a.ensureStatusDir()
	// 새 드라이버 계정은 수집 컨테이너가 헬스 게이트를 넘기 전에 로컬 버스에 있어야 한다.
	// SIGHUP 을 up 앞에서 보낸다 (up --wait 뒤에 보내면 새 collector 가 영영 접속하지 못해 헬스 게이트에서 롤백된다).
	if rr.Localbus.Changed {
		if err := a.reloadLocalbus(ctx, cfg, start, rr.Localbus.NewAccounts); err != nil {
			return fmt.Errorf("localbus reload: %v", err)
		}
	}
	if err := a.Docker.ComposeUp(ctx, a.project(), cfg.HealthGateSeconds); err != nil {
		return err
	}
	_ = restartAll
	return a.afterUp(ctx, cfg, start, true, rr)
}

// afterUp 은 up 뒤의 마무리(settle)다. 로컬 버스 SIGHUP(B16-7)은 up 앞에서 보낸다.
func (a *Agent) afterUp(ctx context.Context, cfg *config.Agent, start time.Time, restartAll bool, rr renderResult) error {
	if err := a.settle(ctx, cfg, start, restartAll, restartTargets(rr)); err != nil {
		return err
	}
	// 로컬 버스 SIGHUP 은 up 앞에서 이미 보냈다 (드라이버 계정이 먼저 있어야 새 collector 가 헬스 게이트를 넘는다).
	return nil
}

// settle 은 `up` 뒤의 마무리다.
//  1. 꺼진 프로파일의 서비스 컨테이너를 지운다 (--remove-orphans 는 compose 에 정의된 서비스를 지우지 않는다).
//  2. compose 가 다시 만들지 않은 컨테이너 가운데 재시작할 것을 재시작한다:
//     릴리스가 바뀌었으면(restartAll) /opt/iiot 아래를 마운트한 것 전부 (bind mount 는 시작 시점의 링크 대상을 잡고 있다),
//     아니면 targets (설정이 바뀐 수집 서비스, cmd, localbus) 만.
//  3. 재시작했으면 헬스 게이트 시간 안에 모두 healthy 인지 다시 본다.
func (a *Agent) settle(ctx context.Context, cfg *config.Agent, start time.Time, restartAll bool, targets map[string]bool) error {
	active, err := a.Docker.ComposeServices(ctx, a.project())
	if err != nil {
		return err
	}
	isActive := map[string]bool{}
	for _, s := range active {
		isActive[s] = true
	}
	cs, err := a.Docker.Containers(ctx)
	if err != nil {
		return err
	}
	restarted := false
	for _, c := range cs {
		if !isActive[c.Service] {
			a.logf("프로파일에서 빠진 서비스 %s 를 지운다", c.Service)
			if err := a.Docker.Remove(ctx, c.ID); err != nil {
				return err
			}
			continue
		}
		if c.StartedAt.Before(start) && (restartAll && a.mountsOpt(c) || targets[c.Service]) {
			a.logf("설정이 바뀐 서비스 %s 를 재시작한다", c.Service)
			if err := a.Docker.Restart(ctx, c.ID); err != nil {
				return err
			}
			restarted = true
		}
	}
	if !restarted {
		return nil
	}
	return a.waitHealthy(ctx, cfg)
}

// waitHealthy 는 헬스 게이트 시간 안에 모든 컨테이너가 running·healthy 인지 본다.
func (a *Agent) waitHealthy(ctx context.Context, cfg *config.Agent) error {
	deadline := a.Now().Add(time.Duration(cfg.HealthGateSeconds) * time.Second)
	for {
		cs, err := a.Docker.Containers(ctx)
		if err != nil {
			return err
		}
		bad := ""
		for _, c := range cs {
			if c.State != "running" || (c.Health != "healthy" && c.Health != "none") {
				bad = c.Service + " " + c.State + "/" + c.Health
			}
		}
		if bad == "" {
			return nil
		}
		if a.Now().After(deadline) {
			return fmt.Errorf("not healthy after restart: %s", bad)
		}
		if !sleepCtx(ctx, a.HealthPoll) {
			return ctx.Err()
		}
	}
}

func (a *Agent) mountsOpt(c dockerx.Container) bool {
	opt := a.P.OptDir() + string(filepath.Separator)
	for _, m := range c.Mounts {
		if strings.HasPrefix(m, opt) {
			return true
		}
	}
	return false
}

// prune 은 오래된 릴리스와 엣지 설정, 드라이버·명령 링크 팩을 지운다. 현재·직전 것은 남긴다 (릴리스는 최근 keepReleases 개, 드라이버는 2개).
func (a *Agent) prune(cfg *config.Agent, st *state.State) {
	keepR := map[string]bool{st.DeployRev: true}
	keepC := map[string]bool{st.ConfigRev: true}
	if st.Previous != nil {
		keepR[st.Previous.DeployRev] = true
		keepC[st.Previous.ConfigRev] = true
	}
	pruneDir(a.P.ReleasesDir(), keepR, cfg.KeepReleases)
	pruneDir(a.P.EdgeConfigsDir(), keepC, cfg.KeepReleases)
	a.pruneDrivers(st)
}

func pruneDir(dir string, keep map[string]bool, n int) {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return
	}
	type item struct {
		name string
		mod  time.Time
	}
	var items []item
	for _, e := range entries {
		if strings.HasSuffix(e.Name(), ".tmp") {
			os.RemoveAll(filepath.Join(dir, e.Name()))
			continue
		}
		info, err := e.Info()
		if err != nil || !e.IsDir() {
			continue
		}
		items = append(items, item{e.Name(), info.ModTime()})
	}
	sort.Slice(items, func(i, j int) bool { return items[i].mod.After(items[j].mod) })
	kept := len(keep)
	for _, it := range items {
		if keep[it.name] {
			continue
		}
		if kept < n {
			kept++
			continue
		}
		os.RemoveAll(filepath.Join(dir, it.name))
	}
}

// Rollback 은 직전 릴리스로 돌아간다 (스펙 02 §4). 지금 조합은 다시 적용하지 않게 표시한다.
func (a *Agent) Rollback(ctx context.Context) error {
	cfg, err := a.loadConfig()
	if err != nil {
		return exitErr(ExitRollback, "등록되지 않았다: %v", err)
	}
	unlock, err := a.lock(true)
	if err != nil {
		return err
	}
	defer unlock()
	st, err := a.loadState()
	if err != nil {
		return exitErr(ExitRollback, "%v", err)
	}
	defer a.saveState(st)
	a.recoverInterrupted(st)
	if st.Previous == nil || st.Previous.Empty() {
		return exitErr(ExitRollback, "되돌릴 직전 릴리스가 없다")
	}
	prev, cur := *st.Previous, st.Pair
	if _, err := os.Stat(a.P.ReleaseDir(prev.DeployRev)); err != nil {
		return exitErr(ExitRollback, "직전 릴리스 %s 가 디스크에 없다", short(prev.DeployRev))
	}
	for n, d := range prev.Drivers.Map() {
		if _, err := os.Stat(filepath.Join(a.P.DriverDir(n, d), "driver.yaml")); err != nil {
			return exitErr(ExitRollback, "직전 조합의 드라이버 %s 가 디스크에 없다", n)
		}
	}
	for n, d := range prev.CmdLinks.Map() {
		if _, err := os.Stat(filepath.Join(a.P.CmdLinkDir(n, d), "cmdlink.yaml")); err != nil {
			return exitErr(ExitRollback, "직전 조합의 명령 링크 %s 가 디스크에 없다", n)
		}
	}
	a.finish(st, state.Syncing)
	st.Pending = &prev
	a.saveState(st)
	if err := a.activate(ctx, cfg, prev, true); err != nil {
		// 지금 릴리스로 다시 올려 둔다
		st.Pending = nil
		rerr := a.activate(ctx, cfg, cur, true)
		st.Recover()
		if rerr != nil {
			a.logf("현재 릴리스 복구 실패: %v", rerr)
		}
		return exitErr(ExitRollback, "롤백 실패: %v", err)
	}
	st.MarkFailed(cur)
	st.Pair, st.Previous, st.Pending = prev, nil, nil
	if ec, err := a.loadEdgeConfig(prev.ConfigRev); err == nil {
		st.Ring = ec.Ring
	}
	st.LastApply = &state.ApplyResult{Ts: a.Now().UnixMilli(), Pair: cur, Result: "rolled_back", Message: "manual rollback"}
	a.finish(st, state.RolledBack)
	a.logf("롤백 완료: deployRev=%s", short(prev.DeployRev))
	return nil
}

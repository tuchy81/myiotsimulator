package agent

import (
	"context"
	"crypto/ecdsa"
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

// BundleMeta 는 bundle.yaml 이다 (CONVENTIONS §8).
type BundleMeta struct {
	APIVersion  string   `yaml:"apiVersion"`
	Kind        string   `yaml:"kind"`
	Version     string   `yaml:"version"`
	ContractVer string   `yaml:"contractVer"`
	MinAgentVer string   `yaml:"minAgentVer"`
	Services    []string `yaml:"services"`
}

// Sync 는 스펙 02 §6.2 의 동기화 1회다.
func (a *Agent) Sync(ctx context.Context) error {
	cfg, err := a.loadConfig()
	if err != nil {
		return exitErr(ExitBundle, "등록되지 않았다 (enroll 먼저): %v", err)
	}
	cert, err := a.LoadCert()
	if err != nil {
		return exitErr(ExitBundle, "엣지 인증서가 없다 (enroll 먼저)")
	}
	unlock, err := a.lock(true)
	if err != nil {
		return exitErr(ExitBundle, "lock: %v", err)
	}
	defer unlock()
	st, err := a.loadState()
	if err != nil {
		return exitErr(ExitBundle, "%v", err)
	}
	defer a.saveState(st)

	a.recoverInterrupted(st)
	if st.State == state.Unenrolled {
		st.State = state.Enrolled
	}
	reg, err := a.registry(cfg)
	if err != nil {
		return exitErr(ExitBundle, "%v", err)
	}
	st.LastSyncTs = a.Now().UnixMilli()
	cand, fetchErr := a.resolve(ctx, cfg, cert.Subject.CommonName, st, reg)
	if fetchErr != nil {
		st.LastSyncError = fetchErr.Error()
		a.logf("동기화: %v", fetchErr)
	} else {
		st.LastSyncError = ""
	}

	var applyErr error
	switch {
	case cand.Empty():
		// 적용할 것이 아직 없다 (첫 등록에서 번들을 받지 못함)
		if st.State == state.Syncing {
			a.finish(st, state.Enrolled)
		}
	case cand == st.Pair || oci.IsUnreachable(fetchErr):
		// 둘 다 그대로이거나 레지스트리에 닿지 않는다: 현재 릴리스로 어긋남만 바로잡는다 (§6.2-3, 4)
		applyErr = a.reconcile(ctx, cfg, st)
	default:
		applyErr = a.apply(ctx, cfg, st, cand)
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
	if applyErr != nil {
		return applyErr
	}
	if fetchErr != nil {
		return &ExitError{Code: ExitBundle, Err: fetchErr}
	}
	return nil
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
func (a *Agent) resolve(ctx context.Context, cfg *config.Agent, certCN string, st *state.State, reg *oci.Client) (state.Pair, error) {
	cand := st.Pair
	var cfgErr, bundleErr error
	pubs, err := oci.LoadPublicKeys(a.P.CosignPub())
	if err != nil {
		return cand, fmt.Errorf("cosign 공개키를 읽을 수 없다: %v", err)
	}
	markSyncing := func() {
		if st.State != state.Syncing {
			a.finish(st, state.Syncing)
			a.saveState(st)
		}
	}

	// 1. 엣지 설정 번들
	cfgRepo := oci.ConfigRepo(cfg.EdgeNodeID)
	cfgDigest, err := reg.Resolve(ctx, oci.Ref{Registry: cfg.Registry, Repo: cfgRepo, Tag: oci.ConfigTag})
	switch {
	case oci.IsUnreachable(err):
		return cand, err
	case err != nil:
		cfgErr = fmt.Errorf("edge config %s: %v", cfgRepo, err)
	case cfgDigest == st.ConfigRev:
		st.InvalidConfig, st.InvalidConfigReason = "", ""
	case cfgDigest == st.InvalidConfig:
		cfgErr = &configInvalidError{st.InvalidConfigReason}
	default:
		markSyncing()
		err := a.fetchConfig(ctx, reg, cfg, certCN, cfgRepo, cfgDigest, pubs)
		if oci.IsUnreachable(err) {
			return cand, err
		}
		if err != nil {
			// 현재 설정을 유지하고 CONFIG_INVALID 로 보고한다 (스펙 00 §8.2)
			st.InvalidConfig, st.InvalidConfigReason = cfgDigest, err.Error()
			cfgErr = &configInvalidError{err.Error()}
			a.logf("엣지 설정 %s 거부: %v", short(cfgDigest), err)
		} else {
			st.InvalidConfig, st.InvalidConfigReason = "", ""
			cand.ConfigRev = cfgDigest
		}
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
		return st.Pair, err
	case err != nil:
		bundleErr = fmt.Errorf("bundle %s:%s: %v", oci.BundleRepo, ec.Ring, err)
	case bDigest == st.DeployRev:
	case st.Rejected[bDigest] != "":
		bundleErr = fmt.Errorf("bundle %s rejected: %s", short(bDigest), st.Rejected[bDigest])
	case st.IsFailed(state.Pair{DeployRev: bDigest, ConfigRev: cand.ConfigRev}):
		// 같은 다이제스트는 다시 시도하지 않는다 (스펙 02 §6.3-6)
		bundleErr = fmt.Errorf("bundle %s failed the health gate before; not retried", short(bDigest))
	default:
		markSyncing()
		err := a.fetchBundle(ctx, reg, cfg, bDigest, pubs)
		if oci.IsUnreachable(err) {
			return st.Pair, err
		}
		if err != nil {
			st.Reject(bDigest, err.Error())
			bundleErr = fmt.Errorf("bundle %s rejected: %v", short(bDigest), err)
			a.logf("번들 %s 거부: %v", short(bDigest), err)
		} else {
			cand.DeployRev = bDigest
		}
	}
	if cand != st.Pair && !cand.Empty() && st.IsFailed(cand) {
		if bundleErr == nil {
			bundleErr = fmt.Errorf("release %s with config %s failed before; not retried", short(cand.DeployRev), short(cand.ConfigRev))
		}
		return st.Pair, bundleErr
	}
	if bundleErr != nil {
		return cand, bundleErr
	}
	return cand, cfgErr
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
	ec, err := edgeconfig.Parse(data)
	if err != nil {
		return err
	}
	if errs := edgeconfig.Validate(ec, certCN); len(errs) > 0 {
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

// fetchBundle: 서명 검증 → 받기 → (메모리에서) 정책 R1–R11, minAgentVer 확인 → /opt/iiot/releases/{digest} 에 푼다.
// 서명이나 정책에 실패한 번들은 디스크에 풀지 않는다 (스펙 02 §7).
func (a *Agent) fetchBundle(ctx context.Context, reg *oci.Client, cfg *config.Agent, digest string, pubs []*ecdsa.PublicKey) error {
	if !paths.ValidDigest(digest) {
		return fmt.Errorf("bad digest %q", digest)
	}
	if err := oci.Verify(ctx, reg, cfg.Registry, oci.BundleRepo, digest, pubs); err != nil {
		return err
	}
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
	ok, err := version.Satisfies(meta.MinAgentVer)
	if err != nil {
		return fmt.Errorf("bundle.yaml minAgentVer: %v", err)
	}
	if !ok {
		return fmt.Errorf("bundle requires agent >= %s (this is %s)", meta.MinAgentVer, version.Version)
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
	if m.Kind != "EdgeBundle" || m.APIVersion != "iiot/v1" {
		return nil, errors.New("bundle.yaml: apiVersion/kind must be iiot/v1 EdgeBundle")
	}
	return &m, nil
}

// renderRelease 는 릴리스 디렉터리에 render/ 를 만들고 신뢰 키를 맞춘다 (스펙 02 §6.4).
func (a *Agent) renderRelease(ctx context.Context, cfg *config.Agent, p state.Pair) (connChanged bool, err error) {
	dir := a.P.ReleaseDir(p.DeployRev)
	meta, err := func() (*BundleMeta, error) {
		b, err := os.ReadFile(filepath.Join(dir, "bundle.yaml"))
		if err != nil {
			return nil, err
		}
		return parseBundleMeta(b)
	}()
	if err != nil {
		return false, err
	}
	ec, err := a.loadEdgeConfig(p.ConfigRev)
	if err != nil {
		return false, err
	}
	connChanged, err = render.Render(dir, render.Input{Registry: cfg.Registry, ContractVer: meta.ContractVer, Config: ec})
	if err != nil {
		return connChanged, err
	}
	if err := render.SyncTrust(filepath.Join(dir, "trust"), a.P.TrustDir()); err != nil {
		return connChanged, err
	}
	// 레지스트리 고정: 치환을 끝낸 이미지가 모두 agent.yaml 의 레지스트리를 가리켜야 한다 (스펙 02 §7)
	images, err := a.Docker.ComposeImages(ctx, dockerx.Project{Dir: dir})
	if err != nil {
		return connChanged, fmt.Errorf("compose config: %v", err)
	}
	for _, img := range images {
		if !strings.HasPrefix(img, cfg.Registry+"/") {
			return connChanged, &pinError{img}
		}
	}
	return connChanged, nil
}

type pinError struct{ image string }

func (e *pinError) Error() string { return "image " + e.image + " is not from the configured registry" }

// reconcile 은 현재 릴리스로 `up -d --wait --remove-orphans` 만 다시 실행한다.
func (a *Agent) reconcile(ctx context.Context, cfg *config.Agent, st *state.State) error {
	if st.Pair.Empty() {
		return nil
	}
	if _, err := a.renderRelease(ctx, cfg, st.Pair); err != nil {
		a.logf("렌더링 실패 (현재 릴리스): %v", err)
	}
	if err := a.pointCurrent(st.DeployRev); err != nil {
		return exitErr(ExitApply, "current link: %v", err)
	}
	start := a.Now()
	if err := a.Docker.ComposeUp(ctx, a.project(), cfg.HealthGateSeconds); err != nil {
		a.logf("현재 릴리스 재적용 실패: %v", err)
		if st.State == state.Running {
			a.finish(st, state.Degraded)
		}
		st.DegradedReasons = []string{"compose up failed for current release"}
		return exitErr(ExitApply, "현재 릴리스를 올리지 못했다: %v", err)
	}
	if err := a.settle(ctx, cfg, start, false); err != nil {
		a.logf("정리 실패: %v", err)
	}
	return nil
}

// apply 는 스펙 02 §6.3 이다. 실패하면 직전 조합으로 되돌린다.
//
// current 링크는 `up` 직전에 새 릴리스로 바꾼다. 번들 compose 가 /opt/iiot/current/... 를 마운트하므로
// 컨테이너를 만들 때 링크가 이미 새 릴리스를 가리켜야 하기 때문이다. 적용 결과(deployRev, configRev)는
// 성공한 뒤에만 state.json 에 적고, 실패하면 링크를 직전 릴리스로 되돌린다.
func (a *Agent) apply(ctx context.Context, cfg *config.Agent, st *state.State, cand state.Pair) error {
	old := st.Pair
	a.finish(st, state.Syncing)
	st.Pending = &cand
	a.saveState(st)
	a.logf("적용 시작: deployRev=%s configRev=%s", short(cand.DeployRev), short(cand.ConfigRev))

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

	connChanged, err := a.renderRelease(ctx, cfg, cand)
	if err != nil {
		var pe *pinError
		if errors.As(err, &pe) {
			st.Reject(cand.DeployRev, err.Error())
		}
		return fail(false, ExitBundle, err)
	}
	if err := a.pointCurrent(cand.DeployRev); err != nil {
		return fail(false, ExitBundle, err)
	}
	start := a.Now()
	if err := a.Docker.ComposePull(ctx, a.project()); err != nil {
		return fail(false, ExitBundle, fmt.Errorf("compose pull: %v", err))
	}
	if err := a.Docker.ComposeUp(ctx, a.project(), cfg.HealthGateSeconds); err != nil {
		return fail(true, ExitApply, fmt.Errorf("health gate: %v", err))
	}
	if err := a.settle(ctx, cfg, start, connChanged || cand.DeployRev != old.DeployRev); err != nil {
		return fail(true, ExitApply, fmt.Errorf("health gate: %v", err))
	}

	if !old.Empty() && old != cand {
		st.Previous = &old
	}
	st.Pair = cand
	if ec, err := a.loadEdgeConfig(cand.ConfigRev); err == nil {
		st.Ring = ec.Ring
	}
	st.Pending = nil
	st.DegradedReasons = nil
	st.LastApply = &state.ApplyResult{Ts: a.Now().UnixMilli(), Pair: cand, Result: "ok"}
	a.finish(st, state.Running)
	a.saveState(st)
	a.prune(cfg, st)
	a.logf("적용 완료: deployRev=%s configRev=%s", short(cand.DeployRev), short(cand.ConfigRev))
	return nil
}

// activate 는 이미 디스크에 있는 조합을 올린다 (롤백 경로). pull 은 하지 않는다.
func (a *Agent) activate(ctx context.Context, cfg *config.Agent, p state.Pair, restartAll bool) error {
	connChanged, err := a.renderRelease(ctx, cfg, p)
	if err != nil {
		return err
	}
	if err := a.pointCurrent(p.DeployRev); err != nil {
		return err
	}
	start := a.Now()
	if err := a.Docker.ComposeUp(ctx, a.project(), cfg.HealthGateSeconds); err != nil {
		return err
	}
	_, _ = connChanged, restartAll
	return a.settle(ctx, cfg, start, true)
}

// settle 은 `up` 뒤의 마무리다.
//  1. 꺼진 프로파일의 서비스 컨테이너를 지운다 (--remove-orphans 는 compose 에 정의된 서비스를 지우지 않는다).
//  2. 릴리스나 커넥터 설정이 바뀌었는데 compose 가 다시 만들지 않은 컨테이너 가운데 /opt/iiot 아래를
//     마운트한 것을 재시작한다 (bind mount 는 시작 시점의 링크 대상을 잡고 있다).
//  3. 재시작했으면 헬스 게이트 시간 안에 모두 healthy 인지 다시 본다.
func (a *Agent) settle(ctx context.Context, cfg *config.Agent, start time.Time, mountsChanged bool) error {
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
		if mountsChanged && c.StartedAt.Before(start) && a.mountsOpt(c) {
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

// prune 은 오래된 릴리스와 엣지 설정을 지운다. 현재·직전 것은 남긴다 (최근 keepReleases 개).
func (a *Agent) prune(cfg *config.Agent, st *state.State) {
	keepR := map[string]bool{st.DeployRev: true}
	keepC := map[string]bool{st.ConfigRev: true}
	if st.Previous != nil {
		keepR[st.Previous.DeployRev] = true
		keepC[st.Previous.ConfigRev] = true
	}
	pruneDir(a.P.ReleasesDir(), keepR, cfg.KeepReleases)
	pruneDir(a.P.EdgeConfigsDir(), keepC, cfg.KeepReleases)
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
		return exitErr(ExitRollback, "lock: %v", err)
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

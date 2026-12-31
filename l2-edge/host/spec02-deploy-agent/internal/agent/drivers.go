package agent

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"github.com/myiot/iiot-agent/internal/cmdlinkpack"
	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/driverpack"
	"github.com/myiot/iiot-agent/internal/edgeconfig"
	"github.com/myiot/iiot-agent/internal/oci"
	"github.com/myiot/iiot-agent/internal/policy"
	"github.com/myiot/iiot-agent/internal/render"
	"github.com/myiot/iiot-agent/internal/state"
)

// 수집 드라이버 팩 처리 (B05 (5), INTERFACES-v2.3). 공통 부분은 packs.go.
//
// 1–4. resolvePacks (서명은 드라이버 키, 종류·매니페스트·스키마 검사, 최근 2개 보관)
// 5. 번들 템플릿으로 render/compose.drivers.yaml, 로컬 버스 ACL·비밀번호를 만든다.
// 6. 합친 compose 에 R1–R13.
// 7. 헬스 게이트에 실패한 드라이버만 직전 다이제스트로 (apply → packRollback).

// LoadDriverManifest 는 풀어 둔 팩의 driver.yaml 을 읽는다.
func (a *Agent) LoadDriverManifest(name, digest string) (*driverpack.Manifest, error) {
	b, err := os.ReadFile(filepath.Join(a.P.DriverDir(name, digest), driverpack.File))
	if err != nil {
		return nil, err
	}
	return driverpack.Parse(b)
}

func (a *Agent) driverVersion(name, digest string) string {
	if m, err := a.LoadDriverManifest(name, digest); err == nil {
		return m.Version
	}
	return short12(digest)
}

func hostVer(meta *BundleMeta) string {
	if meta.CollectorHost == nil {
		return ""
	}
	return meta.CollectorHost.Version
}

// packEnv 는 후보 번들의 키·거부 목록이다 (드라이버·명령 링크 공용).
func (a *Agent) packEnv(ctx context.Context, reg *oci.Client, cfg *config.Agent, st *state.State, ec *edgeconfig.EdgeConfig,
	bundleDigest string, cur state.DriverSet, o SyncOpts, dry bool, markSyncing func()) (resolveCtx, error) {
	bundleDir := a.P.ReleaseDir(bundleDigest)
	keys, kerr := driverKeys(bundleDir)
	deny, err := a.denylist(bundleDir)
	if err != nil {
		return resolveCtx{}, err
	}
	return resolveCtx{reg: reg, cfg: cfg, ring: ec.Ring, cur: cur, keys: keys, kerr: kerr, deny: deny, o: o, dry: dry, markSyncing: markSyncing}, nil
}

// resolveDrivers 는 후보 번들(bundleDigest)과 엣지 설정으로 드라이버 조합을 정한다.
func (a *Agent) resolveDrivers(ctx context.Context, reg *oci.Client, cfg *config.Agent, st *state.State, ec *edgeconfig.EdgeConfig,
	bundleDigest string, o SyncOpts, dry bool, markSyncing func()) (set state.DriverSet, warn, fatal error) {
	meta, err := a.bundleMeta(bundleDigest)
	if err != nil {
		return "", nil, err
	}
	if len(ec.Drivers) == 0 {
		return "", nil, nil
	}
	if meta.DriverTemplate == "" {
		return "", nil, fmt.Errorf("bundle %s has no driverTemplate; drivers %v cannot be run", short(bundleDigest), ec.DriverNames())
	}
	rc, err := a.packEnv(ctx, reg, cfg, st, ec, bundleDigest, st.Pair.Drivers, o, dry, markSyncing)
	if err != nil {
		return "", nil, err
	}
	set, warns, err := a.resolvePacks(ctx, a.driverKind(st, hostVer(meta)), ec.Drivers, rc)
	if err != nil {
		return "", nil, err
	}
	if len(warns) > 0 {
		warn = errors.New(strings.Join(warns, "; "))
	}
	return set, warn, nil
}

// driverVars 는 조합의 드라이버마다 템플릿 변수를 만든다.
func (a *Agent) driverVars(meta *BundleMeta, set state.DriverSet) ([]render.DriverVars, []string, error) {
	var vars []render.DriverVars
	var names []string
	for _, n := range set.Names() {
		d := set.Get(n)
		m, err := a.LoadDriverManifest(n, d)
		if err != nil {
			return nil, nil, fmt.Errorf("driver %s: %v", n, err)
		}
		if meta.CollectorHost == nil {
			return nil, nil, errors.New("bundle.yaml has no collectorHost")
		}
		vars = append(vars, render.DriverVars{Name: n, Version: m.Version, Digest: strings.TrimPrefix(d, "sha256:"),
			HostImage: meta.CollectorHost.Image, Cpus: m.CPUs(), Memory: m.Memory()})
		names = append(names, n)
	}
	return vars, names, nil
}

// driversCompose 는 render/compose.drivers.yaml 내용을 만든다 (템플릿이 없는 번들은 드라이버가 없을 때만 nil).
func (a *Agent) driversCompose(bundleDigest string, meta *BundleMeta, set state.DriverSet) ([]byte, []string, error) {
	if meta.DriverTemplate == "" {
		if set != "" {
			return nil, nil, errors.New("bundle has no driverTemplate")
		}
		return nil, nil, nil
	}
	tmpl, err := os.ReadFile(filepath.Join(a.P.ReleaseDir(bundleDigest), filepath.Clean(meta.DriverTemplate)))
	if err != nil {
		return nil, nil, fmt.Errorf("driver template: %v", err)
	}
	vars, acl, err := a.driverVars(meta, set)
	if err != nil {
		return nil, nil, err
	}
	out, err := render.DriversCompose(tmpl, vars)
	return out, acl, err
}

// checkMergedPolicy 는 compose.yaml + compose.drivers.yaml + compose.cmd.yaml 을 합친 결과에 R1–R13 을 본다 (B05 (5) 6, B16-4).
func (a *Agent) checkMergedPolicy(p state.Pair) error {
	meta, err := a.bundleMeta(p.DeployRev)
	if err != nil {
		return err
	}
	drv, _, err := a.driversCompose(p.DeployRev, meta, p.Drivers)
	if err != nil {
		return err
	}
	cmd, err := a.cmdCompose(p.DeployRev, meta, p.CmdLinks)
	if err != nil {
		return err
	}
	merged, err := os.ReadFile(filepath.Join(a.P.ReleaseDir(p.DeployRev), "compose.yaml"))
	if err != nil {
		return err
	}
	if drv != nil {
		if merged, err = policy.Merge(merged, drv); err != nil {
			return fmt.Errorf("policy violation: R12 %v", err)
		}
	}
	if cmd != nil {
		if merged, err = policy.MergeCmdOverlay(merged, cmd); err != nil {
			return fmt.Errorf("policy violation: R13 %v", err)
		}
	}
	if v := policy.Check(merged); len(v) > 0 {
		return fmt.Errorf("policy violation: %s", strings.Join(v, "; "))
	}
	return nil
}

// renderDrivers 는 release/render 에 compose.drivers.yaml 과 localbus/ 를 쓴다. 로컬 버스 내용이 바뀌었으면 true.
func (a *Agent) renderDrivers(dir string, meta *BundleMeta, ec *edgeconfig.EdgeConfig, set state.DriverSet) (render.LocalbusResult, error) {
	digest := filepath.Base(dir)
	drvFile := filepath.Join(dir, "render", render.DriversComposeFile)
	out, names, err := a.driversCompose(digest, meta, set)
	if err != nil {
		return render.LocalbusResult{}, err
	}
	if out == nil {
		os.Remove(drvFile)
		out = []byte("services: {}\n")
	}
	if meta.DriverTemplate != "" {
		if _, err := render.WriteIfChanged(drvFile, out); err != nil {
			return render.LocalbusResult{}, err
		}
	}
	pw := map[string]string{}
	for _, n := range names {
		p, err := a.localbusPassword(n)
		if err != nil {
			return render.LocalbusResult{}, err
		}
		pw[n] = p
	}
	// 기본 계정 c03·c04·c05 도 엣지마다 무작위 값이다 (감사 A-02, AUDIT-2026-12-31 §5.1). 매 적용 때 렌더링한다.
	// 번들 3.0.0 (고정 계정 파일이 번들에 있음) 은 이 파일을 쓰지 않는다: 그 localbus-render 는 c01-{name} 만 읽는다.
	base := map[string]string{}
	for _, acct := range render.LocalbusBaseAccounts {
		p, err := a.localbusSecret(acct)
		if err != nil {
			return render.LocalbusResult{}, err
		}
		base[acct] = p
	}
	return render.Localbus(dir, render.LocalbusACL(ec, names), base, pw)
}

// localbusPassword 는 드라이버 계정 c01-{name} 의 비밀번호다 (INTERFACES §1.3).
func (a *Agent) localbusPassword(name string) (string, error) { return a.localbusSecret("c01-" + name) }

// localbusSecret 은 로컬 버스 계정(c03, c04, c05, c01-{name}) 의 비밀번호다. 처음 한 번 무작위(24바이트, hex 48자)로 만들어
// /var/lib/iiot/agent/localbus/{계정} (0600, 디렉터리 0700) 에 두고 계속 같은 값을 쓴다. 엣지마다 값이 다르다 (S3-41).
// unenroll --purge 가 보관소를 지운다.
func (a *Agent) localbusSecret(account string) (string, error) {
	dir := a.P.LocalbusSecretsDir()
	p := filepath.Join(dir, account)
	if b, err := os.ReadFile(p); err == nil && len(strings.TrimSpace(string(b))) >= 16 {
		os.Chmod(p, 0o600)
		return strings.TrimSpace(string(b)), nil
	}
	buf := make([]byte, 24)
	if _, err := rand.Read(buf); err != nil {
		return "", err
	}
	pw := hex.EncodeToString(buf)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", err
	}
	os.Chmod(dir, 0o700)
	return pw, config.WriteFileAtomic(p, []byte(pw+"\n"), 0o600)
}

// packRollback 은 헬스 게이트 실패가 바뀐 드라이버 서비스(collector-{name})나, 명령 링크가 바뀐 cmd 서비스에서만 났으면
// 그 드라이버·링크만 직전 다이제스트로 되돌려 다시 올린다 (S3-22, S3-39). 되돌린 조합과 이름("driver x", "cmdlink y")을 돌려준다.
// 해당하지 않으면 nil (조합 전체를 되돌린다).
func (a *Agent) packRollback(ctx context.Context, cfg *config.Agent, st *state.State, old, cand state.Pair, start time.Time) (*state.Pair, []string, error) {
	changedDrv := map[string]bool{}
	for n, d := range cand.Drivers.Map() {
		if old.Drivers.Get(n) != d {
			changedDrv[n] = true
		}
	}
	var changedLinks []string
	for n, d := range cand.CmdLinks.Map() {
		if old.CmdLinks.Get(n) != d {
			changedLinks = append(changedLinks, n)
		}
	}
	sort.Strings(changedLinks)
	if len(changedDrv) == 0 && len(changedLinks) == 0 {
		return nil, nil, nil
	}
	cs, err := a.Docker.Containers(ctx)
	if err != nil {
		return nil, nil, err
	}
	var badDrv []string
	cmdBad := false
	for _, c := range cs {
		if c.State == "running" && (c.Health == "healthy" || c.Health == "none") {
			continue
		}
		n := strings.TrimPrefix(c.Service, "collector-")
		switch {
		case strings.HasPrefix(c.Service, "collector-") && changedDrv[n]:
			badDrv = append(badDrv, n)
		case c.Service == cmdlinkpack.Service && len(changedLinks) > 0:
			cmdBad = true
		default:
			return nil, nil, nil // 드라이버·링크가 아닌 서비스도 실패했다: 조합 전체를 되돌린다
		}
	}
	if len(badDrv) == 0 && !cmdBad {
		return nil, nil, nil
	}
	sort.Strings(badDrv)
	p := cand
	var what []string
	for _, n := range badDrv {
		st.MarkDriverFailed(n, cand.Drivers.Get(n))
		p.Drivers = p.Drivers.With(n, old.Drivers.Get(n))
		what = append(what, "driver "+n)
	}
	if cmdBad {
		// 바뀐 링크만 직전 다이제스트로 (cmd 헬스 + 링크 연결로는 어느 링크인지 가를 수 없어 바뀐 것 전부)
		for _, n := range changedLinks {
			st.MarkCmdLinkFailed(n, cand.CmdLinks.Get(n))
			p.CmdLinks = p.CmdLinks.With(n, old.CmdLinks.Get(n))
			what = append(what, "cmdlink "+n)
		}
	}
	a.logf("%v 만 직전 버전으로 되돌린다", what)
	rr, err := a.renderRelease(ctx, cfg, p)
	if err != nil {
		return nil, nil, err
	}
	a.ensureStatusDir()
	// 새 드라이버 계정은 수집 컨테이너가 헬스 게이트를 넘기 전에 로컬 버스에 있어야 한다.
	// SIGHUP 을 up 앞에서 보낸다 (up --wait 뒤에 보내면 새 collector 가 영영 접속하지 못해 헬스 게이트에서 롤백된다).
	if rr.Localbus.Changed {
		if err := a.reloadLocalbus(ctx, cfg, start, rr.Localbus.NewAccounts); err != nil {
			return nil, nil, fmt.Errorf("localbus reload: %v", err)
		}
	}
	if err := a.Docker.ComposeUp(ctx, a.project(), cfg.HealthGateSeconds); err != nil {
		return nil, nil, err
	}
	if err := a.afterUp(ctx, cfg, start, false, rr); err != nil {
		return nil, nil, err
	}
	return &p, what, nil
}

// pruneDrivers 는 드라이버·명령 링크별로 현재·직전(·개발 설치) 다이제스트만 남긴다 (INTERFACES §1.3, v2.3 §3: 최근 2개).
func (a *Agent) pruneDrivers(st *state.State) {
	prunePacks(a.P.DriversDir(), func(n string) []string {
		keep := []string{st.Pair.Drivers.Get(n), st.PrevDrivers[n], st.DevDrivers[n]}
		if st.Previous != nil {
			keep = append(keep, st.Previous.Drivers.Get(n))
		}
		return keep
	})
	prunePacks(a.P.CmdLinksDir(), func(n string) []string {
		keep := []string{st.Pair.CmdLinks.Get(n), st.PrevCmdLinks[n], st.DevCmdLinks[n]}
		if st.Previous != nil {
			keep = append(keep, st.Previous.CmdLinks.Get(n))
		}
		return keep
	})
}

// ---- 명령: driver ls | show | rollback | install --dev ----

// DriverInfo 는 설치된 드라이버 한 줄이다 (driver ls).
type DriverInfo struct {
	Name      string               `json:"name"`
	Version   string               `json:"version"`
	Digest    string               `json:"digest"`
	Review    string               `json:"review,omitempty"`
	Reviewers int                  `json:"reviewers,omitempty"`
	Service   string               `json:"service"`
	Status    string               `json:"status"`
	Dev       bool                 `json:"dev,omitempty"`
	Devices   []string             `json:"devices,omitempty"`
	Manifest  *driverpack.Manifest `json:"manifest,omitempty"`
	Previous  string               `json:"previous,omitempty"`
}

// Drivers 는 적용 중인 드라이버 목록이다.
func (a *Agent) Drivers(ctx context.Context) ([]DriverInfo, error) {
	st, err := a.loadState()
	if err != nil {
		return nil, err
	}
	var ec *edgeconfig.EdgeConfig
	if st.ConfigRev != "" {
		ec, _ = a.loadEdgeConfig(st.ConfigRev)
	}
	svc := map[string]string{}
	if cs, err := a.Docker.Containers(ctx); err == nil {
		for _, c := range cs {
			svc[c.Service] = c.State + "/" + c.Health
		}
	}
	var out []DriverInfo
	for _, n := range st.Pair.Drivers.Names() {
		d := st.Pair.Drivers.Get(n)
		di := DriverInfo{Name: n, Digest: d, Service: driverService(n), Status: "없음", Dev: st.DevDrivers[n] == d, Previous: st.PrevDrivers[n]}
		if s, ok := svc[di.Service]; ok {
			di.Status = s
		}
		if m, err := a.LoadDriverManifest(n, d); err == nil {
			di.Version, di.Manifest = m.Version, m
			if m.Review != nil {
				di.Review = m.Review.ID
				if m.Review.Reviewers != nil {
					di.Reviewers = *m.Review.Reviewers
				}
			}
		}
		if ec != nil {
			for _, dev := range ec.DevicesOf(n) {
				di.Devices = append(di.Devices, dev.DeviceID)
			}
		}
		out = append(out, di)
	}
	return out, nil
}

// DriverShow 는 드라이버 하나의 driver.yaml 원문, 서명 검증 결과, 물린 장치다.
func (a *Agent) DriverShow(ctx context.Context, name string) (*DriverInfo, string, string, error) {
	list, err := a.Drivers(ctx)
	if err != nil {
		return nil, "", "", err
	}
	for i := range list {
		di := &list[i]
		if di.Name != name {
			continue
		}
		raw, _ := os.ReadFile(filepath.Join(a.P.DriverDir(name, di.Digest), driverpack.File))
		sig := a.verifyDriverNow(ctx, di)
		return di, string(raw), sig, nil
	}
	return nil, "", "", exitErr(2, "드라이버 %s 는 적용돼 있지 않다", name)
}

// verifyDriverNow 는 지금 레지스트리의 서명 태그를 번들 드라이버 키로 다시 검증한다.
func (a *Agent) verifyDriverNow(ctx context.Context, di *DriverInfo) string {
	if di.Dev {
		return "서명 없음 (개발 빌드 로컬 설치)"
	}
	cfg, err := a.loadConfig()
	if err != nil {
		return "확인 불가: " + err.Error()
	}
	st, _ := a.loadState()
	return a.verifyPackNow(ctx, cfg, st, driverpack.Repo(di.Name), di.Digest)
}

// verifyPackNow 는 지금 레지스트리의 서명 태그를 번들 드라이버 키(드라이버·명령 링크 공용)로 다시 검증한다.
func (a *Agent) verifyPackNow(ctx context.Context, cfg *config.Agent, st *state.State, repo, digest string) string {
	keys, err := driverKeys(a.P.ReleaseDir(st.DeployRev))
	if err != nil || len(keys) == 0 {
		return "확인 불가: 번들에 driver-sign-*.pub 가 없다"
	}
	reg, err := a.registry(cfg)
	if err != nil {
		return "확인 불가: " + err.Error()
	}
	if err := oci.Verify(ctx, reg, cfg.Registry, repo, digest, keys); err != nil {
		if oci.IsUnreachable(err) {
			return "설치 때 검증됨 (지금은 레지스트리에 닿지 않음)"
		}
		return "실패: " + err.Error()
	}
	return fmt.Sprintf("통과 (드라이버 서명 키 %d개 중 하나)", len(keys))
}

// DriverRollback 은 그 드라이버만 직전 다이제스트로 되돌린다. 지금 다이제스트는 다시 적용하지 않게 표시한다.
func (a *Agent) DriverRollback(ctx context.Context, name string) error {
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
	cur := st.Pair.Drivers.Get(name)
	prev := st.PrevDrivers[name]
	if cur == "" {
		return exitErr(ExitRollback, "드라이버 %s 는 적용돼 있지 않다", name)
	}
	if prev == "" || prev == cur {
		return exitErr(ExitRollback, "드라이버 %s 의 직전 버전이 없다", name)
	}
	if _, err := a.LoadDriverManifest(name, prev); err != nil {
		return exitErr(ExitRollback, "드라이버 %s 의 직전 버전 %s 가 디스크에 없다", name, short12(prev))
	}
	old := st.Pair
	p := st.Pair
	p.Drivers = p.Drivers.With(name, prev)
	if err := a.activate(ctx, cfg, p, false); err != nil {
		if rerr := a.activate(ctx, cfg, old, false); rerr != nil {
			a.logf("현재 조합 복구 실패: %v", rerr)
		}
		return exitErr(ExitRollback, "드라이버 롤백 실패: %v", err)
	}
	st.MarkDriverFailed(name, cur)
	st.Pair = p
	st.ClearAppliedFailures()
	st.PrevDrivers[name] = cur
	st.LastApply = &state.ApplyResult{Ts: a.Now().UnixMilli(), Pair: p, Result: "rolled_back", Message: "manual driver rollback " + name}
	a.logf("드라이버 %s 를 %s 로 되돌렸다", name, short12(prev))
	return nil
}

// DriverInstallDev 는 무서명 팩을 로컬에 설치한다. 개발 빌드(--dev)에만 있다 (아키텍처 §6.5.1 MUST).
// 엣지 설정의 drivers 에 그 이름이 있어야 쓰인다. 설치 뒤 동기화를 한 번 한다.
func (a *Agent) DriverInstallDev(ctx context.Context, file string) (string, error) {
	if !a.Dev || !devBuild {
		return "", exitErr(2, "driver install 은 개발 빌드의 --dev 에서만 쓸 수 있다")
	}
	tgz, err := os.ReadFile(file)
	if err != nil {
		return "", exitErr(ExitBundle, "%v", err)
	}
	files, err := oci.ReadBundle(tgz)
	if err != nil {
		return "", exitErr(ExitBundle, "%v", err)
	}
	raw := oci.FindFile(files, driverpack.File)
	if raw == nil {
		if oci.FindFile(files, cmdlinkpack.File) != nil {
			return "", exitErr(ExitBundle, "pack is a command link (cmdlink.yaml); use cmdlink install")
		}
		return "", exitErr(ExitBundle, "pack has no driver.yaml")
	}
	m, err := driverpack.Parse(raw)
	if err != nil {
		return "", exitErr(ExitBundle, "%v", err)
	}
	h := sha256.Sum256(tgz)
	digest := "sha256:" + hex.EncodeToString(h[:])
	hv := ""
	unlock, err := a.lock(true)
	if err != nil {
		return "", err
	}
	st, err := a.loadState()
	if err != nil {
		unlock()
		return "", exitErr(ExitBundle, "%v", err)
	}
	if st.DeployRev != "" {
		if meta, err := a.bundleMeta(st.DeployRev); err == nil {
			hv = hostVer(meta)
		}
	}
	if err := a.unpackPack(a.driverKind(st, hv), tgz, m.Name, digest); err != nil {
		unlock()
		return "", exitErr(ExitBundle, "%v", err)
	}
	if st.DevDrivers == nil {
		st.DevDrivers = map[string]string{}
	}
	st.DevDrivers[m.Name] = digest
	a.saveState(st)
	unlock()
	_, err = a.SyncWith(ctx, SyncOpts{Trigger: "manual"})
	return m.Name + " " + m.Version + " (" + short12(digest) + ")", err
}

// devBuild 는 cmd/iiot-agent 가 빌드 태그에 따라 정한다 (prod 빌드는 false).
var devBuild = true

// SetDevBuild 는 운영 빌드에서 false 로 부른다.
func SetDevBuild(v bool) { devBuild = v }

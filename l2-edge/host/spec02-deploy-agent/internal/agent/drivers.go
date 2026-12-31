package agent

import (
	"context"
	"crypto/ecdsa"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"

	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/driverpack"
	"github.com/myiot/iiot-agent/internal/edgeconfig"
	"github.com/myiot/iiot-agent/internal/oci"
	"github.com/myiot/iiot-agent/internal/policy"
	"github.com/myiot/iiot-agent/internal/render"
	"github.com/myiot/iiot-agent/internal/state"
)

// 드라이버 팩 처리 (B05 (5), INTERFACES §1.1·1.3).
//
// 1. 엣지 설정의 drivers (+ N-1 의 conn-{name}) 를 버전 또는 ring 태그로 다이제스트에 푼다.
// 2. 공통 번들 trust/driver-sign-*.pub 로만 서명을 검증한다 (번들 키 cosign.pub 는 쓰지 않는다, S3-20).
// 3. driver.yaml 검사 (DriverManifestValidator 와 같은 규칙), 거부 목록, minHostVer ≤ collectorHost.version.
// 4. /opt/iiot/drivers/{name}/{digest hex}/ 에 푼다 (드라이버별 최근 2개).
// 5. 번들 템플릿으로 render/compose.drivers.yaml, 로컬 버스 ACL·비밀번호를 만든다.
// 6. 합친 compose 에 R1–R12.
// 7. 헬스 게이트에 실패한 드라이버만 직전 다이제스트로 (apply → driverRollback).

// driverKeys 는 번들 trust/ 의 driver-sign-*.pub 를 읽는다 (현재 + 다음, 최대 2개).
func driverKeys(bundleDir string) ([]*ecdsa.PublicKey, error) {
	files, _ := filepath.Glob(filepath.Join(bundleDir, "trust", "driver-sign-*.pub"))
	sort.Strings(files)
	var out []*ecdsa.PublicKey
	for _, f := range files {
		ks, err := oci.LoadPublicKeys(f)
		if err != nil {
			return nil, fmt.Errorf("%s: %v", filepath.Base(f), err)
		}
		out = append(out, ks...)
	}
	return out, nil
}

func (a *Agent) denylist(bundleDir string) (map[string]bool, error) {
	b, err := os.ReadFile(filepath.Join(bundleDir, "config", "driver-denylist.yaml"))
	if errors.Is(err, os.ErrNotExist) {
		return map[string]bool{}, nil
	}
	if err != nil {
		return nil, err
	}
	return driverpack.ParseDenylist(b)
}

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

// resolveDrivers 는 후보 번들(bundleDigest)과 엣지 설정으로 드라이버 조합을 정한다.
// warn: 적용은 하되 종료 20 으로 알릴 오류 (현재 다이제스트를 유지했거나 거부 목록 때문에 직전 버전으로 되돌림).
// fatal: 조합 전체를 적용하지 않는다 (기존 수집 유지, S3-21).
func (a *Agent) resolveDrivers(ctx context.Context, reg *oci.Client, cfg *config.Agent, st *state.State, ec *edgeconfig.EdgeConfig,
	bundleDigest string, o SyncOpts, dry bool, markSyncing func()) (set state.DriverSet, warn, fatal error) {
	bundleDir := a.P.ReleaseDir(bundleDigest)
	meta, err := a.bundleMeta(bundleDigest)
	if err != nil {
		return "", nil, err
	}
	names := ec.EffectiveDrivers()
	if meta.DriverTemplate == "" {
		// 드라이버 템플릿이 없는 번들 (1.x): 내장 3종은 번들의 정적 collector 서비스가 맡는다
		var jar []string
		for _, n := range names {
			if !edgeconfig.IsBuiltinDriver(n) {
				jar = append(jar, n)
			}
		}
		if len(jar) > 0 {
			return "", nil, fmt.Errorf("bundle %s has no driverTemplate; drivers %v need bundle >= 2.0.0", short(bundleDigest), jar)
		}
		return "", nil, nil
	}
	keys, kerr := driverKeys(bundleDir)
	deny, err := a.denylist(bundleDir)
	if err != nil {
		return "", nil, err
	}
	hv := hostVer(meta)
	cur := st.Pair.Drivers
	out := map[string]string{}
	canWrite := map[string]bool{}
	var warns []string

	// usable 은 이미 풀어 둔 다이제스트를 이 번들로 쓸 수 있는지 본다.
	usable := func(name, digest string) error {
		if digest == "" {
			return errors.New("no digest")
		}
		if deny[digest] {
			return fmt.Errorf("driver %s %s is on the denylist", name, short(digest))
		}
		m, err := a.LoadDriverManifest(name, digest)
		if err != nil {
			return fmt.Errorf("driver %s %s not unpacked", name, short(digest))
		}
		if errs := driverpack.Validate(m, name, hv); len(errs) > 0 {
			return fmt.Errorf("driver %s: %s", name, strings.Join(errs, "; "))
		}
		canWrite[name] = m.CanWrite()
		return nil
	}

	for _, name := range names {
		if !driverpack.IsName(name) {
			return "", nil, fmt.Errorf("driver name invalid: %s", name)
		}
		// 개발 빌드의 무서명 로컬 설치가 우선한다 (driver install --dev)
		if d := st.DevDrivers[name]; d != "" && a.Dev {
			if err := usable(name, d); err != nil {
				return "", nil, fmt.Errorf("dev driver %s: %v", name, err)
			}
			out[name] = d
			continue
		}
		tag := ec.Ring
		if drv := ec.Driver(name); drv != nil && drv.Version != nil {
			tag = *drv.Version
		}
		repo := driverpack.Repo(name)
		digest, rerr := reg.Resolve(ctx, oci.Ref{Registry: cfg.Registry, Repo: repo, Tag: tag})
		if oci.IsUnreachable(rerr) {
			return "", nil, rerr
		}
		var perr error // 이 드라이버를 새 다이제스트로 쓸 수 없는 이유
		switch {
		case rerr != nil:
			perr = fmt.Errorf("driver %s:%s: %v", repo, tag, rerr)
		case deny[digest]:
			perr = fmt.Errorf("driver %s %s is on the denylist", name, short(digest))
		case st.RejectedDrivers[digest] != "" && !o.RetryFailed:
			perr = fmt.Errorf("driver %s %s rejected: %s", name, short(digest), st.RejectedDrivers[digest])
		case st.IsDriverFailed(name, digest) && !o.RetryFailed:
			perr = fmt.Errorf("driver %s %s failed the health gate before; not retried", name, short(digest))
		default:
			if _, err := os.Stat(filepath.Join(a.P.DriverDir(name, digest), driverpack.File)); err != nil {
				markSyncing()
				if kerr != nil {
					perr = kerr
				} else if err := a.fetchDriver(ctx, reg, cfg, name, digest, keys, hv); err != nil {
					if oci.IsUnreachable(err) {
						return "", nil, err
					}
					if !dry {
						st.RejectDriver(digest, err.Error())
					}
					perr = fmt.Errorf("driver %s %s rejected: %v", name, short(digest), err)
				}
			}
			if perr == nil {
				perr = usable(name, digest)
			}
		}
		if perr == nil {
			out[name] = digest
			continue
		}
		a.logf("드라이버 %s: %v", name, perr)
		// 지금 쓰는 다이제스트 → 직전 다이제스트 순으로 대신 쓴다 (거부 목록에 오른 것이 적용돼 있었으면 직전 버전으로, S3-30)
		fallback := ""
		for _, d := range []string{cur.Get(name), st.PrevDrivers[name]} {
			if d != "" && d != digest && usable(name, d) == nil {
				fallback = d
				break
			}
		}
		if fallback == "" {
			return "", nil, perr
		}
		out[name] = fallback
		warns = append(warns, perr.Error()+" (keeping "+short12(fallback)+")")
	}
	// 팩으로 하는 엣지 설정 검사 (allowWrite ↔ write 권한, EdgeConfigValidator catalog 부분)
	if errs := edgeconfig.ValidateCatalog(ec, canWrite); len(errs) > 0 {
		return "", nil, fmt.Errorf("edge config vs driver packs: %s", strings.Join(errs, "; "))
	}
	if len(warns) > 0 {
		warn = errors.New(strings.Join(warns, "; "))
	}
	return state.NewDriverSet(out), warn, nil
}

// fetchDriver: 서명(드라이버 키) → 받기 → driver.yaml 검사 → 푼다. 실패하면 디스크에 남기지 않는다.
func (a *Agent) fetchDriver(ctx context.Context, reg *oci.Client, cfg *config.Agent, name, digest string, keys []*ecdsa.PublicKey, hv string) error {
	repo := driverpack.Repo(name)
	if err := oci.Verify(ctx, reg, cfg.Registry, repo, digest, keys); err != nil {
		return err
	}
	tgz, err := oci.FetchArtifact(ctx, reg, cfg.Registry, repo, digest, driverpack.ArtifactType, driverpack.LayerType, driverpack.MaxPackBytes)
	if err != nil {
		return err
	}
	return a.unpackDriver(tgz, name, digest, hv)
}

// unpackDriver 는 팩 tar.gz 를 메모리에서 검사한 뒤 /opt/iiot/drivers/{name}/{hex}/ 에 푼다.
func (a *Agent) unpackDriver(tgz []byte, name, digest, hv string) error {
	files, err := oci.ReadBundle(tgz)
	if err != nil {
		return err
	}
	raw := oci.FindFile(files, driverpack.File)
	if raw == nil {
		return errors.New("pack has no driver.yaml")
	}
	m, err := driverpack.Parse(raw)
	if err != nil {
		return err
	}
	if errs := driverpack.Validate(m, name, hv); len(errs) > 0 {
		return errors.New(strings.Join(errs, "; "))
	}
	dir := a.P.DriverDir(name, digest)
	tmp := dir + ".tmp"
	os.RemoveAll(tmp)
	if err := oci.WriteBundle(files, tmp); err != nil {
		os.RemoveAll(tmp)
		return err
	}
	os.RemoveAll(dir)
	if err := os.Rename(tmp, dir); err != nil {
		return err
	}
	a.logf("드라이버 %s %s (%s) 를 풀었다", name, m.Version, short12(digest))
	return nil
}

// driverVars 는 조합의 드라이버마다 템플릿 변수를 만든다.
func (a *Agent) driverVars(meta *BundleMeta, ec *edgeconfig.EdgeConfig, set state.DriverSet) ([]render.DriverVars, []render.DriverACL, error) {
	var vars []render.DriverVars
	var acl []render.DriverACL
	for _, n := range set.Names() {
		d := set.Get(n)
		m, err := a.LoadDriverManifest(n, d)
		if err != nil {
			return nil, nil, fmt.Errorf("driver %s: %v", n, err)
		}
		allow := false
		if drv := ec.Driver(n); drv != nil {
			allow = drv.WriteAllowed() && m.CanWrite()
		}
		vars = append(vars, render.DriverVars{Name: n, Version: m.Version, Digest: strings.TrimPrefix(d, "sha256:"),
			HostImage: meta.CollectorHost.Image, Cpus: m.CPUs(), Memory: m.Memory(), AllowWrite: allow})
		acl = append(acl, render.DriverACL{Name: n, AllowWrite: allow})
	}
	return vars, acl, nil
}

// driversCompose 는 render/compose.drivers.yaml 내용을 만든다 (템플릿이 없는 번들은 nil).
func (a *Agent) driversCompose(bundleDigest string, meta *BundleMeta, ec *edgeconfig.EdgeConfig, set state.DriverSet) ([]byte, []render.DriverACL, error) {
	if meta.DriverTemplate == "" {
		return nil, nil, nil
	}
	tmpl, err := os.ReadFile(filepath.Join(a.P.ReleaseDir(bundleDigest), filepath.Clean(meta.DriverTemplate)))
	if err != nil {
		return nil, nil, fmt.Errorf("driver template: %v", err)
	}
	vars, acl, err := a.driverVars(meta, ec, set)
	if err != nil {
		return nil, nil, err
	}
	out, err := render.DriversCompose(tmpl, vars)
	return out, acl, err
}

// checkMergedPolicy 는 compose.yaml + compose.drivers.yaml 을 합친 결과에 R1–R12 를 본다 (B05 (5) 6).
func (a *Agent) checkMergedPolicy(p state.Pair, ec *edgeconfig.EdgeConfig) error {
	meta, err := a.bundleMeta(p.DeployRev)
	if err != nil {
		return err
	}
	drv, _, err := a.driversCompose(p.DeployRev, meta, ec, p.Drivers)
	if err != nil {
		return err
	}
	if drv == nil {
		return nil
	}
	base, err := os.ReadFile(filepath.Join(a.P.ReleaseDir(p.DeployRev), "compose.yaml"))
	if err != nil {
		return err
	}
	merged, err := policy.Merge(base, drv)
	if err != nil {
		return fmt.Errorf("policy violation: %v", err)
	}
	if v := policy.Check(merged); len(v) > 0 {
		return fmt.Errorf("policy violation: %s", strings.Join(v, "; "))
	}
	return nil
}

// renderDrivers 는 release/render 에 compose.drivers.yaml 과 localbus/ 를 쓴다. 로컬 버스 내용이 바뀌었으면 true.
func (a *Agent) renderDrivers(dir string, meta *BundleMeta, ec *edgeconfig.EdgeConfig, set state.DriverSet) (bool, error) {
	digest := filepath.Base(dir)
	drvFile := filepath.Join(dir, "render", render.DriversComposeFile)
	out, acl, err := a.driversCompose(digest, meta, ec, set)
	if err != nil {
		return false, err
	}
	if out == nil {
		os.Remove(drvFile)
		return false, nil
	}
	if _, err := render.WriteIfChanged(drvFile, out); err != nil {
		return false, err
	}
	pw := map[string]string{}
	for _, d := range acl {
		p, err := a.localbusPassword(d.Name)
		if err != nil {
			return false, err
		}
		pw[d.Name] = p
	}
	return render.Localbus(dir, render.LocalbusACL(ec, acl), pw)
}

// localbusPassword 는 드라이버 계정 c01-{name} 의 비밀번호다. 처음 한 번 무작위로 만들고 계속 같은 값을 쓴다 (INTERFACES §1.3).
func (a *Agent) localbusPassword(name string) (string, error) {
	p := filepath.Join(a.P.LocalbusSecretsDir(), "c01-"+name)
	if b, err := os.ReadFile(p); err == nil && len(strings.TrimSpace(string(b))) >= 16 {
		return strings.TrimSpace(string(b)), nil
	}
	buf := make([]byte, 24)
	if _, err := rand.Read(buf); err != nil {
		return "", err
	}
	pw := hex.EncodeToString(buf)
	if err := os.MkdirAll(a.P.LocalbusSecretsDir(), 0o700); err != nil {
		return "", err
	}
	return pw, config.WriteFileAtomic(p, []byte(pw+"\n"), 0o600)
}

// driverRollback 은 헬스 게이트 실패가 바뀐 드라이버 서비스에서만 났으면 그 드라이버만 직전 다이제스트로 되돌려 다시 올린다.
// 되돌린 조합과 드라이버 이름을 돌려준다. 해당하지 않으면 nil.
func (a *Agent) driverRollback(ctx context.Context, cfg *config.Agent, st *state.State, old, cand state.Pair, start interface{}) (*state.Pair, []string, error) {
	changed := map[string]bool{}
	for n, d := range cand.Drivers.Map() {
		if old.Drivers.Get(n) != d {
			changed[n] = true
		}
	}
	if len(changed) == 0 {
		return nil, nil, nil
	}
	cs, err := a.Docker.Containers(ctx)
	if err != nil {
		return nil, nil, err
	}
	var bad []string
	for _, c := range cs {
		if c.State == "running" && (c.Health == "healthy" || c.Health == "none") {
			continue
		}
		n := strings.TrimPrefix(c.Service, "collector-")
		if !strings.HasPrefix(c.Service, "collector-") || !changed[n] {
			return nil, nil, nil // 드라이버가 아닌 서비스도 실패했다: 조합 전체를 되돌린다
		}
		bad = append(bad, n)
	}
	if len(bad) == 0 {
		return nil, nil, nil
	}
	sort.Strings(bad)
	p := cand
	for _, n := range bad {
		st.MarkDriverFailed(n, cand.Drivers.Get(n))
		p.Drivers = p.Drivers.With(n, old.Drivers.Get(n))
	}
	a.logf("드라이버 %v 만 직전 버전으로 되돌린다", bad)
	if _, err := a.renderRelease(ctx, cfg, p); err != nil {
		return nil, nil, err
	}
	a.ensureStatusDir()
	if err := a.Docker.ComposeUp(ctx, a.project(), cfg.HealthGateSeconds); err != nil {
		return nil, nil, err
	}
	return &p, bad, nil
}

// pruneDrivers 는 드라이버별로 현재·직전(·개발 설치) 다이제스트만 남긴다 (INTERFACES §1.3: 최근 2개).
func (a *Agent) pruneDrivers(st *state.State) {
	names, _ := os.ReadDir(a.P.DriversDir())
	for _, n := range names {
		if !n.IsDir() {
			continue
		}
		keep := map[string]bool{}
		for _, d := range []string{st.Pair.Drivers.Get(n.Name()), st.PrevDrivers[n.Name()], st.DevDrivers[n.Name()]} {
			if d != "" {
				keep[strings.TrimPrefix(d, "sha256:")] = true
			}
		}
		if st.Previous != nil {
			if d := st.Previous.Drivers.Get(n.Name()); d != "" {
				keep[strings.TrimPrefix(d, "sha256:")] = true
			}
		}
		dir := filepath.Join(a.P.DriversDir(), n.Name())
		entries, _ := os.ReadDir(dir)
		for _, e := range entries {
			if !keep[e.Name()] {
				os.RemoveAll(filepath.Join(dir, e.Name()))
			}
		}
	}
}

// ---- 명령: driver ls | show | rollback | install --dev ----

// DriverInfo 는 설치된 드라이버 한 줄이다 (driver ls).
type DriverInfo struct {
	Name       string               `json:"name"`
	Version    string               `json:"version"`
	Digest     string               `json:"digest"`
	Caps       []string             `json:"capabilities"`
	AllowWrite bool                 `json:"allowWrite"`
	Review     string               `json:"review,omitempty"`
	Service    string               `json:"service"`
	Status     string               `json:"status"`
	Dev        bool                 `json:"dev,omitempty"`
	Devices    []string             `json:"devices,omitempty"`
	Manifest   *driverpack.Manifest `json:"manifest,omitempty"`
	Previous   string               `json:"previous,omitempty"`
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
			di.Version, di.Caps, di.Manifest = m.Version, m.Capabilities, m
			if m.Review != nil {
				di.Review = m.Review.ID
			}
			if ec != nil {
				if drv := ec.Driver(n); drv != nil {
					di.AllowWrite = drv.WriteAllowed() && m.CanWrite()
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
	keys, err := driverKeys(a.P.ReleaseDir(st.DeployRev))
	if err != nil || len(keys) == 0 {
		return "확인 불가: 번들에 driver-sign-*.pub 가 없다"
	}
	reg, err := a.registry(cfg)
	if err != nil {
		return "확인 불가: " + err.Error()
	}
	if err := oci.Verify(ctx, reg, cfg.Registry, driverpack.Repo(di.Name), di.Digest, keys); err != nil {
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
	if err == nil && st.DeployRev != "" {
		if meta, err := a.bundleMeta(st.DeployRev); err == nil {
			hv = hostVer(meta)
		}
	}
	if err := a.unpackDriver(tgz, m.Name, digest, hv); err != nil {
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

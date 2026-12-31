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

	"github.com/myiot/iiot-agent/internal/cmdlinkpack"
	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/connschema"
	"github.com/myiot/iiot-agent/internal/driverpack"
	"github.com/myiot/iiot-agent/internal/edgeconfig"
	"github.com/myiot/iiot-agent/internal/oci"
	"github.com/myiot/iiot-agent/internal/state"
)

// 팩 처리 공통 부분 (수집 드라이버 B05 (5), 명령 링크 B16-4, INTERFACES-v2.3 §3).
//
// 1. 엣지 설정의 drivers / commandLinks 를 버전 또는 ring 태그로 다이제스트에 푼다.
// 2. 공통 번들 trust/driver-sign-*.pub 로만 서명을 검증한다 (두 종류 공용, D-7. 번들 키 cosign.pub 는 쓰지 않는다).
// 3. 저장소(iiot/edge-driver/ ↔ iiot/edge-cmdlink/)·artifactType·layer 미디어 타입·kind 가 그 종류인지 본다.
//    같은 키로 서명하므로 종류 확인이 경계다.
// 4. 매니페스트 검사(driver.yaml / cmdlink.yaml, Java 검증기와 같은 규칙), 스키마 필수(D-4)·프로파일 v1, 거부 목록.
// 5. /opt/iiot/{drivers|cmdlinks}/{name}/{digest hex}/ 에 푼다 (이름별 최근 2개).

// packKind 는 팩 종류 하나의 규칙이다.
type packKind struct {
	what         string // 오류 문구의 종류 이름 ("driver", "command link")
	repoPrefix   string
	artifactType string
	layerType    string
	manifest     string // 이 종류의 매니페스트 파일
	other        string // 반대 종류의 매니페스트 파일 (있으면 거부)
	otherWhat    string
	maxBytes     int64
	dir          func(name, digest string) string
	// check 는 매니페스트 원문을 검사한다. ver 는 번들이 고정한 실행 버전 (수집 호스트 / cmd).
	check func(raw []byte, name, ver string) (version string, errs []string, err error)
	ver   string
	// 상태 기록 (종류별)
	dev      map[string]string
	prev     map[string]string
	rejected map[string]string
	isFailed func(name, digest string) bool
	reject   func(digest, reason string)
}

func (a *Agent) driverKind(st *state.State, hostVer string) *packKind {
	return &packKind{what: "driver", repoPrefix: driverpack.RepoPrefix, artifactType: driverpack.ArtifactType,
		layerType: driverpack.LayerType, manifest: driverpack.File, other: cmdlinkpack.File, otherWhat: "command link",
		maxBytes: driverpack.MaxPackBytes, dir: a.P.DriverDir,
		check: func(raw []byte, name, ver string) (string, []string, error) {
			m, err := driverpack.Parse(raw)
			if err != nil {
				return "", nil, err
			}
			return m.Version, driverpack.Validate(m, name, ver), nil
		},
		ver: hostVer, dev: st.DevDrivers, prev: st.PrevDrivers, rejected: st.RejectedDrivers,
		isFailed: st.IsDriverFailed, reject: st.RejectDriver}
}

func (a *Agent) cmdlinkKind(st *state.State, cmdVer string) *packKind {
	return &packKind{what: "command link", repoPrefix: cmdlinkpack.RepoPrefix, artifactType: cmdlinkpack.ArtifactType,
		layerType: cmdlinkpack.LayerType, manifest: cmdlinkpack.File, other: driverpack.File, otherWhat: "collector driver",
		maxBytes: cmdlinkpack.MaxPackBytes, dir: a.P.CmdLinkDir,
		check: func(raw []byte, name, ver string) (string, []string, error) {
			m, err := cmdlinkpack.Parse(raw)
			if err != nil {
				return "", nil, err
			}
			return m.Version, cmdlinkpack.Validate(m, name, ver), nil
		},
		ver: cmdVer, dev: st.DevCmdLinks, prev: st.PrevCmdLinks, rejected: st.RejectedCmdLinks,
		isFailed: st.IsCmdLinkFailed, reject: st.RejectCmdLink}
}

// driverKeys 는 번들 trust/ 의 driver-sign-*.pub 를 읽는다 (현재 + 다음, 최대 2개). 수집 드라이버·명령 링크 공용 (D-7).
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
	if len(out) == 0 {
		return nil, errors.New("bundle has no trust/driver-sign-*.pub")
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

// packVersion 은 풀어 둔 팩의 매니페스트 버전이다 (없으면 다이제스트 앞 7자).
func (a *Agent) packVersion(k *packKind, name, digest string) string {
	if raw, err := os.ReadFile(filepath.Join(k.dir(name, digest), k.manifest)); err == nil {
		if v, _, err := k.check(raw, name, ""); err == nil && v != "" {
			return v
		}
	}
	return short12(digest)
}

// packSchema 는 풀어 둔 팩의 커넥터 스키마다. 없거나 프로파일 밖이면 nil, 이유.
func (a *Agent) packSchema(k *packKind, name, digest string) (*connschema.Schema, error) {
	raw, err := os.ReadFile(filepath.Join(k.dir(name, digest), driverpack.SchemaFile))
	if err != nil {
		return nil, fmt.Errorf("%s %s has no %s", k.what, name, driverpack.SchemaFile)
	}
	return connschema.Parse(raw)
}

// resolveCtx 는 resolvePacks 한 번의 입력이다.
type resolveCtx struct {
	reg         *oci.Client
	cfg         *config.Agent
	ring        string
	cur         state.DriverSet
	keys        []*ecdsa.PublicKey
	kerr        error
	deny        map[string]bool
	o           SyncOpts
	dry         bool
	markSyncing func()
}

// resolvePacks 는 팩 참조 목록으로 조합을 정한다.
// warn: 적용은 하되 종료 20 으로 알릴 오류 (현재 다이제스트를 유지했거나 거부 목록 때문에 직전 버전으로 되돌림).
// fatal: 조합 전체를 적용하지 않는다 (기존 수집·명령 유지).
func (a *Agent) resolvePacks(ctx context.Context, k *packKind, refs []edgeconfig.PackRef, rc resolveCtx) (state.DriverSet, []string, error) {
	out := map[string]string{}
	var warns []string
	// usable 은 이미 풀어 둔 다이제스트를 이 번들로 쓸 수 있는지 본다.
	usable := func(name, digest string) error {
		if digest == "" {
			return errors.New("no digest")
		}
		if rc.deny[digest] {
			return fmt.Errorf("%s %s %s is on the denylist", k.what, name, short(digest))
		}
		raw, err := os.ReadFile(filepath.Join(k.dir(name, digest), k.manifest))
		if err != nil {
			return fmt.Errorf("%s %s %s not unpacked", k.what, name, short(digest))
		}
		_, errs, err := k.check(raw, name, k.ver)
		if err != nil {
			return err
		}
		if len(errs) > 0 {
			return fmt.Errorf("%s %s: %s", k.what, name, strings.Join(errs, "; "))
		}
		if _, err := a.packSchema(k, name, digest); err != nil {
			return fmt.Errorf("%s %s: %v", k.what, name, err)
		}
		return nil
	}
	seen := map[string]bool{}
	for _, ref := range refs {
		name := ref.Name
		if seen[name] {
			continue
		}
		seen[name] = true
		if !driverpack.IsName(name) {
			return "", nil, fmt.Errorf("%s name invalid: %s", k.what, name)
		}
		// 개발 빌드의 무서명 로컬 설치가 우선한다 (install --dev)
		if d := k.dev[name]; d != "" && a.Dev {
			if err := usable(name, d); err != nil {
				return "", nil, fmt.Errorf("dev %s %s: %v", k.what, name, err)
			}
			out[name] = d
			continue
		}
		tag := rc.ring
		if ref.Version != nil {
			tag = *ref.Version
		}
		repo := k.repoPrefix + name
		digest, rerr := rc.reg.Resolve(ctx, oci.Ref{Registry: rc.cfg.Registry, Repo: repo, Tag: tag})
		if oci.IsUnreachable(rerr) {
			return "", nil, rerr
		}
		var perr error // 이 팩을 새 다이제스트로 쓸 수 없는 이유
		switch {
		case rerr != nil:
			perr = fmt.Errorf("%s %s:%s: %v", k.what, repo, tag, rerr)
		case rc.deny[digest]:
			perr = fmt.Errorf("%s %s %s is on the denylist", k.what, name, short(digest))
		case k.rejected[digest] != "" && !rc.o.RetryFailed:
			perr = fmt.Errorf("%s %s %s rejected: %s", k.what, name, short(digest), k.rejected[digest])
		case k.isFailed(name, digest) && !rc.o.RetryFailed:
			perr = fmt.Errorf("%s %s %s failed the health gate before; not retried", k.what, name, short(digest))
		default:
			if _, err := os.Stat(filepath.Join(k.dir(name, digest), k.manifest)); err != nil {
				rc.markSyncing()
				if rc.kerr != nil {
					perr = rc.kerr
				} else if err := a.fetchPack(ctx, rc.reg, rc.cfg, k, name, digest, rc.keys); err != nil {
					if oci.IsUnreachable(err) {
						return "", nil, err
					}
					if !rc.dry {
						k.reject(digest, err.Error())
					}
					perr = fmt.Errorf("%s %s %s rejected: %v", k.what, name, short(digest), err)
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
		a.logf("%s %s: %v", k.what, name, perr)
		// 지금 쓰는 다이제스트 → 직전 다이제스트 순으로 대신 쓴다 (거부 목록에 오른 것이 적용돼 있었으면 직전 버전으로, S3-30)
		fallback := ""
		for _, d := range []string{rc.cur.Get(name), k.prev[name]} {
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
	return state.NewDriverSet(out), warns, nil
}

// fetchPack: 서명(드라이버 키) → 받기(artifactType·layer 가 그 종류인지) → 검사 → 푼다. 실패하면 디스크에 남기지 않는다.
func (a *Agent) fetchPack(ctx context.Context, reg *oci.Client, cfg *config.Agent, k *packKind, name, digest string, keys []*ecdsa.PublicKey) error {
	repo := k.repoPrefix + name
	if err := oci.Verify(ctx, reg, cfg.Registry, repo, digest, keys); err != nil {
		return err
	}
	tgz, err := oci.FetchArtifact(ctx, reg, cfg.Registry, repo, digest, k.artifactType, k.layerType, k.maxBytes)
	if err != nil {
		return fmt.Errorf("not a %s pack: %v", k.what, err)
	}
	return a.unpackPack(k, tgz, name, digest)
}

// checkPack 은 팩 tar.gz 를 메모리에서 검사한다: 종류(매니페스트 파일·kind), 매니페스트 규칙, 스키마 필수(D-4)·프로파일 v1.
func checkPack(k *packKind, files []oci.BundleFile, name string) (version string, err error) {
	raw := oci.FindFile(files, k.manifest)
	if raw == nil {
		if oci.FindFile(files, k.other) != nil {
			return "", fmt.Errorf("pack is a %s (%s), not a %s", k.otherWhat, k.other, k.what)
		}
		return "", fmt.Errorf("pack has no %s", k.manifest)
	}
	if oci.FindFile(files, k.other) != nil {
		return "", fmt.Errorf("pack has both %s and %s", k.manifest, k.other)
	}
	v, errs, err := k.check(raw, name, k.ver)
	if err != nil {
		return "", err
	}
	if len(errs) > 0 {
		return "", errors.New(strings.Join(errs, "; "))
	}
	if _, err := driverpack.PackSchema(files); err != nil {
		return "", err
	}
	return v, nil
}

// unpackPack 은 검사한 뒤 {dir}/{name}/{hex}/ 에 푼다. name 이 비면 매니페스트의 이름을 쓴다 (--dev 설치).
func (a *Agent) unpackPack(k *packKind, tgz []byte, name, digest string) error {
	files, err := oci.ReadBundle(tgz)
	if err != nil {
		return err
	}
	v, err := checkPack(k, files, name)
	if err != nil {
		return err
	}
	dir := k.dir(name, digest)
	tmp := dir + ".tmp"
	os.RemoveAll(tmp)
	if err := os.MkdirAll(filepath.Dir(dir), 0o755); err != nil {
		return err
	}
	if err := oci.WriteBundle(files, tmp); err != nil {
		os.RemoveAll(tmp)
		return err
	}
	os.RemoveAll(dir)
	if err := os.Rename(tmp, dir); err != nil {
		return err
	}
	a.logf("%s %s %s (%s) 를 풀었다", k.what, name, v, short12(digest))
	return nil
}

// catalog 는 조합의 팩으로 엣지 설정 검증용 카탈로그를 만든다 (PackCatalog, B16-2).
func (a *Agent) catalog(st *state.State, drivers, links state.DriverSet) *edgeconfig.Catalog {
	c := &edgeconfig.Catalog{Drivers: map[string]*edgeconfig.Pack{}, CommandLinks: map[string]*edgeconfig.Pack{}}
	fill := func(k *packKind, set state.DriverSet, dst map[string]*edgeconfig.Pack) {
		for n, d := range set.Map() {
			s, _ := a.packSchema(k, n, d)
			dst[n] = &edgeconfig.Pack{Name: n, Version: a.packVersion(k, n, d), Schema: s}
		}
	}
	fill(a.driverKind(st, ""), drivers, c.Drivers)
	fill(a.cmdlinkKind(st, ""), links, c.CommandLinks)
	return c
}

// prunePacks 는 이름별로 현재·직전(·개발 설치) 다이제스트만 남긴다 (최근 2개).
func prunePacks(root string, keepOf func(name string) []string) {
	names, _ := os.ReadDir(root)
	for _, n := range names {
		if !n.IsDir() {
			continue
		}
		keep := map[string]bool{}
		for _, d := range keepOf(n.Name()) {
			if d != "" {
				keep[strings.TrimPrefix(d, "sha256:")] = true
			}
		}
		dir := filepath.Join(root, n.Name())
		entries, _ := os.ReadDir(dir)
		for _, e := range entries {
			if !keep[e.Name()] {
				os.RemoveAll(filepath.Join(dir, e.Name()))
			}
		}
	}
}

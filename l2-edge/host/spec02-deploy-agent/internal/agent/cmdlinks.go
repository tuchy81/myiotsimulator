package agent

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"github.com/myiot/iiot-agent/internal/cmdlinkpack"
	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/driverpack"
	"github.com/myiot/iiot-agent/internal/edgeconfig"
	"github.com/myiot/iiot-agent/internal/oci"
	"github.com/myiot/iiot-agent/internal/render"
	"github.com/myiot/iiot-agent/internal/state"
)

// 명령 링크 팩 처리 (B16-4, INTERFACES-v2.3 §3).
//
// 엣지 설정 commandLinks → 다이제스트 → 서명(드라이버 키, D-7) → 저장소 iiot/edge-cmdlink/·layer 미디어 타입·kind 확인
// → cmdlink.yaml 검사(review.reviewers ≥ 2, minCmdVer ≤ 번들 cmd.version) → 스키마 필수 → /opt/iiot/cmdlinks/{name}/{hex}/ (최근 2개)
// → render/compose.cmd.yaml (번들 cmdLinkTemplate) → R1–R13 → up (-f compose.yaml -f compose.drivers.yaml -f compose.cmd.yaml).
// 링크 갱신이 헬스 게이트를 못 넘으면 그 링크만 직전 다이제스트로 (packRollback).

func cmdVer(meta *BundleMeta) string {
	if meta.Cmd == nil {
		return ""
	}
	return meta.Cmd.Version
}

// LoadCmdLinkManifest 는 풀어 둔 팩의 cmdlink.yaml 을 읽는다.
func (a *Agent) LoadCmdLinkManifest(name, digest string) (*cmdlinkpack.Manifest, error) {
	b, err := os.ReadFile(filepath.Join(a.P.CmdLinkDir(name, digest), cmdlinkpack.File))
	if err != nil {
		return nil, err
	}
	return cmdlinkpack.Parse(b)
}

func (a *Agent) cmdLinkVersion(name, digest string) string {
	if m, err := a.LoadCmdLinkManifest(name, digest); err == nil {
		return m.Version
	}
	return short12(digest)
}

// resolveCmdLinks 는 명령 링크 조합을 정한다. cmd 프로파일이 꺼져 있거나 commandLinks 가 비면 받지 않는다.
func (a *Agent) resolveCmdLinks(ctx context.Context, reg *oci.Client, cfg *config.Agent, st *state.State, ec *edgeconfig.EdgeConfig,
	bundleDigest string, o SyncOpts, dry bool, markSyncing func()) (set state.DriverSet, warn, fatal error) {
	if len(ec.CommandLinks) == 0 || !ec.HasProfile("cmd") {
		return "", nil, nil
	}
	meta, err := a.bundleMeta(bundleDigest)
	if err != nil {
		return "", nil, err
	}
	if meta.CmdLinkTemplate == "" {
		return "", nil, fmt.Errorf("bundle %s has no cmdLinkTemplate; command links %v cannot be mounted", short(bundleDigest), ec.CommandLinkNames())
	}
	rc, err := a.packEnv(ctx, reg, cfg, st, ec, bundleDigest, st.Pair.CmdLinks, o, dry, markSyncing)
	if err != nil {
		return "", nil, err
	}
	set, warns, err := a.resolvePacks(ctx, a.cmdlinkKind(st, cmdVer(meta)), ec.CommandLinks, rc)
	if err != nil {
		return "", nil, err
	}
	if len(warns) > 0 {
		warn = errors.New(strings.Join(warns, "; "))
	}
	return set, warn, nil
}

// cmdCompose 는 render/compose.cmd.yaml 내용이다. 번들에 cmdLinkTemplate 이 없으면 링크가 없을 때만 nil.
func (a *Agent) cmdCompose(bundleDigest string, meta *BundleMeta, set state.DriverSet) ([]byte, error) {
	if meta.CmdLinkTemplate == "" {
		if set != "" {
			return nil, errors.New("bundle has no cmdLinkTemplate")
		}
		return nil, nil
	}
	tmpl, err := os.ReadFile(filepath.Join(a.P.ReleaseDir(bundleDigest), filepath.Clean(meta.CmdLinkTemplate)))
	if err != nil {
		return nil, fmt.Errorf("cmd-links template: %v", err)
	}
	var vars []render.CmdLinkVars
	for _, n := range set.Names() {
		d := set.Get(n)
		m, err := a.LoadCmdLinkManifest(n, d)
		if err != nil {
			return nil, fmt.Errorf("command link %s: %v", n, err)
		}
		vars = append(vars, render.CmdLinkVars{Name: n, Version: m.Version, Digest: strings.TrimPrefix(d, "sha256:")})
	}
	return render.CmdLinksCompose(tmpl, vars)
}

// renderCmd 는 release/render/compose.cmd.yaml 을 쓴다 (템플릿이 없는 번들은 지운다).
func (a *Agent) renderCmd(dir string, meta *BundleMeta, set state.DriverSet) error {
	f := filepath.Join(dir, "render", render.CmdComposeFile)
	out, err := a.cmdCompose(filepath.Base(dir), meta, set)
	if err != nil {
		return err
	}
	if out == nil {
		os.Remove(f)
		return nil
	}
	_, err = render.WriteIfChanged(f, out)
	return err
}

// ---- 명령: cmdlink ls | show | rollback | install --dev ----

// CmdLinkInfo 는 적용 중인 명령 링크 한 줄이다 (cmdlink ls).
type CmdLinkInfo struct {
	Name      string                `json:"name"`
	Version   string                `json:"version"`
	Digest    string                `json:"digest"`
	Review    string                `json:"review,omitempty"`
	Reviewers int                   `json:"reviewers,omitempty"`
	Dev       bool                  `json:"dev,omitempty"`
	Devices   []string              `json:"devices,omitempty"`
	Previous  string                `json:"previous,omitempty"`
	Service   string                `json:"service"`
	Status    string                `json:"status"`
	Manifest  *cmdlinkpack.Manifest `json:"manifest,omitempty"`
}

// CmdLinks 는 적용 중인 명령 링크 목록이다.
func (a *Agent) CmdLinks(ctx context.Context) ([]CmdLinkInfo, error) {
	st, err := a.loadState()
	if err != nil {
		return nil, err
	}
	var ec *edgeconfig.EdgeConfig
	if st.ConfigRev != "" {
		ec, _ = a.loadEdgeConfig(st.ConfigRev)
	}
	status := "없음"
	if cs, err := a.Docker.Containers(ctx); err == nil {
		for _, c := range cs {
			if c.Service == cmdlinkpack.Service {
				status = c.State + "/" + c.Health
			}
		}
	}
	var out []CmdLinkInfo
	for _, n := range st.Pair.CmdLinks.Names() {
		d := st.Pair.CmdLinks.Get(n)
		ci := CmdLinkInfo{Name: n, Digest: d, Dev: st.DevCmdLinks[n] == d, Previous: st.PrevCmdLinks[n], Service: cmdlinkpack.Service, Status: status}
		if m, err := a.LoadCmdLinkManifest(n, d); err == nil {
			ci.Version, ci.Manifest = m.Version, m
			if m.Review != nil {
				ci.Review = m.Review.ID
				if m.Review.Reviewers != nil {
					ci.Reviewers = *m.Review.Reviewers
				}
			}
		}
		if ec != nil {
			for _, dev := range ec.DevicesOfLink(n) {
				ci.Devices = append(ci.Devices, dev.DeviceID)
			}
		}
		out = append(out, ci)
	}
	return out, nil
}

// CmdLinkShow 는 명령 링크 하나의 cmdlink.yaml 원문, 서명 검증 결과, 물린 장치다.
func (a *Agent) CmdLinkShow(ctx context.Context, name string) (*CmdLinkInfo, string, string, error) {
	list, err := a.CmdLinks(ctx)
	if err != nil {
		return nil, "", "", err
	}
	for i := range list {
		ci := &list[i]
		if ci.Name != name {
			continue
		}
		raw, _ := os.ReadFile(filepath.Join(a.P.CmdLinkDir(name, ci.Digest), cmdlinkpack.File))
		sig := "서명 없음 (개발 빌드 로컬 설치)"
		if !ci.Dev {
			cfg, err := a.loadConfig()
			if err != nil {
				sig = "확인 불가: " + err.Error()
			} else {
				st, _ := a.loadState()
				sig = a.verifyPackNow(ctx, cfg, st, cmdlinkpack.Repo(name), ci.Digest)
			}
		}
		return ci, string(raw), sig, nil
	}
	return nil, "", "", exitErr(2, "명령 링크 %s 는 적용돼 있지 않다", name)
}

// CmdLinkRollback 은 그 명령 링크만 직전 다이제스트로 되돌린다. 지금 다이제스트는 다시 적용하지 않게 표시한다.
func (a *Agent) CmdLinkRollback(ctx context.Context, name string) error {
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
	cur := st.Pair.CmdLinks.Get(name)
	prev := st.PrevCmdLinks[name]
	if cur == "" {
		return exitErr(ExitRollback, "명령 링크 %s 는 적용돼 있지 않다", name)
	}
	if prev == "" || prev == cur {
		return exitErr(ExitRollback, "명령 링크 %s 의 직전 버전이 없다", name)
	}
	if _, err := a.LoadCmdLinkManifest(name, prev); err != nil {
		return exitErr(ExitRollback, "명령 링크 %s 의 직전 버전 %s 가 디스크에 없다", name, short12(prev))
	}
	old := st.Pair
	p := st.Pair
	p.CmdLinks = p.CmdLinks.With(name, prev)
	if err := a.checkMergedPolicy(p); err != nil {
		return exitErr(ExitRollback, "%v", err)
	}
	if err := a.activate(ctx, cfg, p, false); err != nil {
		if rerr := a.activate(ctx, cfg, old, false); rerr != nil {
			a.logf("현재 조합 복구 실패: %v", rerr)
		}
		return exitErr(ExitRollback, "명령 링크 롤백 실패: %v", err)
	}
	st.MarkCmdLinkFailed(name, cur)
	st.Pair = p
	st.ClearAppliedFailures()
	if st.PrevCmdLinks == nil {
		st.PrevCmdLinks = map[string]string{}
	}
	st.PrevCmdLinks[name] = cur
	st.LastApply = &state.ApplyResult{Ts: a.Now().UnixMilli(), Pair: p, Result: "rolled_back", Message: "manual cmdlink rollback " + name}
	a.logf("명령 링크 %s 를 %s 로 되돌렸다", name, short12(prev))
	return nil
}

// CmdLinkInstallDev 는 무서명 명령 링크 팩을 로컬에 설치한다. 개발 빌드(--dev)에만 있다.
// 엣지 설정의 commandLinks 에 그 이름이 있어야 쓰인다. 설치 뒤 동기화를 한 번 한다.
func (a *Agent) CmdLinkInstallDev(ctx context.Context, file string) (string, error) {
	if !a.Dev || !devBuild {
		return "", exitErr(2, "cmdlink install 은 개발 빌드의 --dev 에서만 쓸 수 있다")
	}
	tgz, err := os.ReadFile(file)
	if err != nil {
		return "", exitErr(ExitBundle, "%v", err)
	}
	files, err := oci.ReadBundle(tgz)
	if err != nil {
		return "", exitErr(ExitBundle, "%v", err)
	}
	raw := oci.FindFile(files, cmdlinkpack.File)
	if raw == nil {
		if oci.FindFile(files, driverpack.File) != nil {
			return "", exitErr(ExitBundle, "pack is a collector driver (driver.yaml); use driver install")
		}
		return "", exitErr(ExitBundle, "pack has no cmdlink.yaml")
	}
	m, err := cmdlinkpack.Parse(raw)
	if err != nil {
		return "", exitErr(ExitBundle, "%v", err)
	}
	h := sha256.Sum256(tgz)
	digest := "sha256:" + hex.EncodeToString(h[:])
	unlock, err := a.lock(true)
	if err != nil {
		return "", err
	}
	st, err := a.loadState()
	if err != nil {
		unlock()
		return "", exitErr(ExitBundle, "%v", err)
	}
	cv := ""
	if st.DeployRev != "" {
		if meta, err := a.bundleMeta(st.DeployRev); err == nil {
			cv = cmdVer(meta)
		}
	}
	if err := a.unpackPack(a.cmdlinkKind(st, cv), tgz, m.Name, digest); err != nil {
		unlock()
		return "", exitErr(ExitBundle, "%v", err)
	}
	if st.DevCmdLinks == nil {
		st.DevCmdLinks = map[string]string{}
	}
	st.DevCmdLinks[m.Name] = digest
	a.saveState(st)
	unlock()
	_, err = a.SyncWith(ctx, SyncOpts{Trigger: "manual"})
	return m.Name + " " + m.Version + " (" + short12(digest) + ")", err
}

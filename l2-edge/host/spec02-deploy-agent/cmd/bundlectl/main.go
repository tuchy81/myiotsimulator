// bundlectl 은 번들 아티팩트를 만들고 서명·검증하는 도구다 (CONVENTIONS §8).
package main

import (
	"context"
	"flag"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/myiot/iiot-agent/internal/cmdlinkpack"
	"github.com/myiot/iiot-agent/internal/connschema"
	"github.com/myiot/iiot-agent/internal/driverpack"
	"github.com/myiot/iiot-agent/internal/edgeconfig"
	"github.com/myiot/iiot-agent/internal/oci"
	"github.com/myiot/iiot-agent/internal/policy"
)

const usage = `bundlectl — IIoT 번들 도구 (CONVENTIONS §8)

  bundlectl push-bundle --dir <번들 디렉터리> --ref <registry>/iiot/edge-bundle:<ring> --key cosign.key [--plain-http] [--no-sign] [--no-policy]
  bundlectl push-config --file edge-config.yaml --ref <registry>/iiot/edge-config/<edge>:current --key cosign.key [--plain-http] [--no-sign] [--no-validate]
  bundlectl verify --ref <ref> --pub cosign.pub [--plain-http]
  bundlectl policy --compose compose.yaml [--drivers compose.drivers.yaml] [--cmd compose.cmd.yaml]   # R1–R13 (합친 결과), 위반이면 종료 코드 1
  bundlectl push-driver (--dir <팩 디렉터리> | --file driver.tar.gz) --registry <host> --key driver-sign.key [--ring ring-5] [--plain-http] [--no-sign] [--no-validate]
  bundlectl verify-driver --ref <registry>/iiot/edge-driver/<name>:<tag> --pub driver-sign.pub [--plain-http] [--host-ver 3.0.0]
  bundlectl push-cmdlink (--dir <팩 디렉터리> | --file cmdlink.tar.gz) --registry <host> --key driver-sign.key [--ring ring-5] [--plain-http] [--no-sign] [--no-validate]
  bundlectl verify-cmdlink --ref <registry>/iiot/edge-cmdlink/<name>:<tag> --pub driver-sign.pub [--plain-http] [--cmd-ver 3.0.0]
  bundlectl migrate-config --file in.yaml [-o out.yaml]   # iiot/v1 → iiot/v2 (계약 2.0). 0 문제 없음, 3 변환했지만 사람이 고칠 곳 있음, 1 오류

팩(드라이버·명령 링크)은 schema/connector.schema.json(커넥터 스키마 프로파일 v1)이 없거나 프로파일 밖이면 게시를 거부한다 (D-4).
명령 링크는 드라이버 서명 키로 서명하고(D-7) cmdlink.yaml 의 review.reviewers 가 2 이상이어야 한다.

--no-validate (시험용): 검사 실패를 출력만 하고 게시한다. 엣지(C15)는 같은 검사를 다시 하므로 그런 아티팩트는 엣지에서 거부된다.
  push-config: 스키마 검증을 건너뛴다. push-driver·push-cmdlink: 매니페스트·스키마 검사 실패를 넘긴다.
  넘기지 못하는 것: 매니페스트가 없거나 읽을 수 없는 팩, 그리고 명령 링크의 검수 규칙(review.id, review.reviewers ≥ 2).
  PLC 쓰기 코드는 --no-validate 로도 1인 검수로 게시할 수 없다.

저장소 이름은 소문자로 바꿔 쓴다 (OCI 규칙). 예: iiot/edge-config/WELD-EDGE-012 → iiot/edge-config/weld-edge-012
레지스트리 인증이 필요하면 환경변수 BUNDLECTL_USER / BUNDLECTL_PASSWORD (Basic).
`

func die(format string, a ...interface{}) {
	fmt.Fprintf(os.Stderr, "bundlectl: "+format+"\n", a...)
	os.Exit(1)
}

func client(plain bool) *oci.Client {
	return &oci.Client{PlainHTTP: plain, HTTP: &http.Client{Timeout: 2 * time.Minute},
		Username: os.Getenv("BUNDLECTL_USER"), Password: os.Getenv("BUNDLECTL_PASSWORD")}
}

func main() {
	if len(os.Args) < 2 {
		fmt.Fprint(os.Stderr, usage)
		os.Exit(2)
	}
	cmd := os.Args[1]
	fs := flag.NewFlagSet(cmd, flag.ExitOnError)
	dir := fs.String("dir", "", "번들 디렉터리")
	file := fs.String("file", "", "edge-config.yaml")
	refS := fs.String("ref", "", "<registry>/<repo>:<tag>")
	key := fs.String("key", "", "cosign.key (PKCS#8 PEM, ECDSA P-256)")
	pub := fs.String("pub", "", "cosign.pub")
	plain := fs.Bool("plain-http", false, "평문 HTTP 레지스트리")
	noSign := fs.Bool("no-sign", false, "서명하지 않는다")
	noPolicy := fs.Bool("no-policy", false, "push-bundle 에서 정책 검사를 건너뛴다 (시험용 bad 번들)")
	noValidate := fs.Bool("no-validate", false, "시험용: push-config 스키마 검증, push-driver·push-cmdlink 팩 검사 실패를 넘긴다 (명령 링크의 검수 규칙 reviewers ≥ 2 는 넘기지 못한다)")
	compose := fs.String("compose", "", "compose.yaml")
	drivers := fs.String("drivers", "", "policy: 함께 검사할 render/compose.drivers.yaml")
	cmdOv := fs.String("cmd", "", "policy: 함께 검사할 render/compose.cmd.yaml (명령 링크 덧씌움, R13)")
	cmdVer := fs.String("cmd-ver", "", "verify-cmdlink: cmd(C04) 버전 (minCmdVer 검사)")
	outFile := fs.String("o", "", "migrate-config: 출력 파일 (없으면 표준 출력)")
	registry := fs.String("registry", "", "push-driver: 레지스트리 host[:port]")
	ring := fs.String("ring", "", "push-driver: 옮길 ring 태그 (예 ring-5)")
	hostVer := fs.String("host-ver", "", "verify-driver: 수집 호스트 버전 (minHostVer 검사)")
	fs.Parse(os.Args[2:])
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
	defer cancel()

	push := func(artifactType, layerType, title string, data []byte) {
		ref, err := oci.ParseRef(*refS)
		if err != nil {
			die("%v", err)
		}
		if ref.Tag == "" {
			die("--ref 에 태그가 필요하다")
		}
		c := client(*plain)
		digest, err := oci.PushArtifact(ctx, c, ref, artifactType, layerType, title, data)
		if err != nil {
			die("push: %v", err)
		}
		if !*noSign {
			if *key == "" {
				die("--key 가 필요하다 (또는 --no-sign)")
			}
			k, err := oci.LoadPrivateKey(*key)
			if err != nil {
				die("key: %v", err)
			}
			if err := oci.Sign(ctx, c, ref.Registry, ref.Repo, digest, k); err != nil {
				die("sign: %v", err)
			}
		}
		fmt.Printf("%s@%s\n", ref.Registry+"/"+ref.Repo, digest)
		fmt.Fprintf(os.Stderr, "pushed %s (%s, signed=%v)\n", ref, digest, !*noSign)
	}

	switch cmd {
	case "push-bundle":
		if *dir == "" || *refS == "" {
			die("--dir 와 --ref 가 필요하다")
		}
		comp, err := os.ReadFile(filepath.Join(*dir, "compose.yaml"))
		if err != nil {
			die("%v", err)
		}
		if _, err := os.Stat(filepath.Join(*dir, "bundle.yaml")); err != nil {
			die("%v", err)
		}
		if v := policy.Check(comp); len(v) > 0 {
			for _, x := range v {
				fmt.Fprintln(os.Stderr, "policy:", x)
			}
			if !*noPolicy {
				die("정책 위반 %d건 (엣지가 거부한다). 시험용이면 --no-policy", len(v))
			}
		}
		data, err := oci.PackDir(*dir)
		if err != nil {
			die("%v", err)
		}
		push(oci.ArtifactBundle, oci.MediaBundleLayer, "bundle.tar.gz", data)
	case "push-config":
		if *file == "" || *refS == "" {
			die("--file 과 --ref 가 필요하다")
		}
		data, err := os.ReadFile(*file)
		if err != nil {
			die("%v", err)
		}
		if !*noValidate {
			// 구조(iiot/v1·옛 필드·알 수 없는 필드) + 공통 검사. 팩 스키마 검사는 콘솔(D11 카탈로그)과 C15 가 한다
			if errs := edgeconfig.Check(data, "", nil); len(errs) > 0 {
				die("edge-config 검증 실패: %s", strings.Join(errs, "; "))
			}
		}
		push(oci.ArtifactConfig, oci.MediaConfigLayer, "edge-config.yaml", data)
	case "verify":
		if *refS == "" || *pub == "" {
			die("--ref 와 --pub 가 필요하다")
		}
		ref, err := oci.ParseRef(*refS)
		if err != nil {
			die("%v", err)
		}
		pubs, err := oci.LoadPublicKeys(*pub)
		if err != nil {
			die("pub: %v", err)
		}
		c := client(*plain)
		digest, err := c.Resolve(ctx, ref)
		if err != nil {
			die("%v", err)
		}
		if err := oci.Verify(ctx, c, ref.Registry, ref.Repo, digest, pubs); err != nil {
			die("%v", err)
		}
		fmt.Printf("OK %s@%s\n", ref.Registry+"/"+ref.Repo, digest)
	case "push-driver":
		pushPack(ctx, client(*plain), driverKind, *dir, *file, *registry, *key, *ring, *noSign, *noValidate)
	case "verify-driver":
		verifyPack(ctx, client(*plain), driverKind, *refS, *pub, *hostVer)
	case "push-cmdlink":
		pushPack(ctx, client(*plain), cmdlinkKind, *dir, *file, *registry, *key, *ring, *noSign, *noValidate)
	case "verify-cmdlink":
		verifyPack(ctx, client(*plain), cmdlinkKind, *refS, *pub, *cmdVer)
	case "migrate-config":
		migrateConfig(*file, *outFile)
	case "policy":
		if *compose == "" {
			die("--compose 가 필요하다")
		}
		comp, err := os.ReadFile(*compose)
		if err != nil {
			die("%v", err)
		}
		if *drivers != "" {
			d, err := os.ReadFile(*drivers)
			if err != nil {
				die("%v", err)
			}
			if comp, err = policy.Merge(comp, d); err != nil {
				fmt.Println("R12 " + err.Error())
				os.Exit(1)
			}
		}
		if *cmdOv != "" {
			d, err := os.ReadFile(*cmdOv)
			if err != nil {
				die("%v", err)
			}
			if comp, err = policy.MergeCmdOverlay(comp, d); err != nil {
				fmt.Println("R13 " + err.Error())
				os.Exit(1)
			}
		}
		v := policy.Check(comp)
		for _, x := range v {
			fmt.Println(x)
		}
		if len(v) > 0 {
			os.Exit(1)
		}
		fmt.Println("OK")
	case "help", "-h", "--help":
		fmt.Print(usage)
	default:
		fmt.Fprint(os.Stderr, usage)
		os.Exit(2)
	}
}

// packKind 는 팩 종류 하나의 게시 규칙이다 (수집 드라이버 INTERFACES §1.1, 명령 링크 v2.3 §3).
type packKind struct {
	what, repoPrefix, artifactType, layerType, manifest, other, title string
	maxBytes                                                          int64
	// check 는 매니페스트를 검사하고 이름·버전을 돌려준다. ver 는 수집 호스트 / cmd 버전 (비면 생략).
	check func(raw []byte, expectedName, ver string) (name, version string, errs []string, err error)
	// strict 는 --no-validate 로도 넘길 수 없는 규칙이다 (없으면 nil). 명령 링크: 검수 규칙 (감사 2026-12-31).
	strict func(raw []byte) []string
}

var driverKind = packKind{what: "driver", repoPrefix: driverpack.RepoPrefix, artifactType: driverpack.ArtifactType,
	layerType: driverpack.LayerType, manifest: driverpack.File, other: cmdlinkpack.File, title: "driver.tar.gz", maxBytes: driverpack.MaxPackBytes,
	check: func(raw []byte, name, ver string) (string, string, []string, error) {
		m, err := driverpack.Parse(raw)
		if err != nil {
			return "", "", nil, err
		}
		return m.Name, m.Version, driverpack.Validate(m, name, ver), nil
	}}

var cmdlinkKind = packKind{what: "command link", repoPrefix: cmdlinkpack.RepoPrefix, artifactType: cmdlinkpack.ArtifactType,
	layerType: cmdlinkpack.LayerType, manifest: cmdlinkpack.File, other: driverpack.File, title: "cmdlink.tar.gz", maxBytes: cmdlinkpack.MaxPackBytes,
	check: func(raw []byte, name, ver string) (string, string, []string, error) {
		m, err := cmdlinkpack.Parse(raw)
		if err != nil {
			return "", "", nil, err
		}
		return m.Name, m.Version, cmdlinkpack.Validate(m, name, ver), nil
	},
	// PLC 쓰기 코드의 2인 검수는 시험용 우회(--no-validate)로도 건너뛰지 않는다
	strict: func(raw []byte) []string {
		m, err := cmdlinkpack.Parse(raw)
		if err != nil {
			return []string{err.Error()}
		}
		var e []string
		driverpack.ReviewCheck(&e, m.Review, cmdlinkpack.MinReviewers, " for a command link")
		return e
	}}

// checkPackFiles 는 팩 내용을 검사한다: 종류(매니페스트), 매니페스트 규칙, 스키마 필수·프로파일 v1 (D-4).
func checkPackFiles(k packKind, files []oci.BundleFile, expectedName, ver string) (name, version string, errs []string) {
	raw := oci.FindFile(files, k.manifest)
	if raw == nil {
		if oci.FindFile(files, k.other) != nil {
			return "", "", []string{fmt.Sprintf("팩에 %s 가 있다: %s 팩이 아니다", k.other, k.what)}
		}
		return "", "", []string{"팩에 " + k.manifest + " 이 없다"}
	}
	if oci.FindFile(files, k.other) != nil {
		errs = append(errs, fmt.Sprintf("팩에 %s 와 %s 가 함께 있다", k.manifest, k.other))
	}
	name, version, verrs, err := k.check(raw, expectedName, ver)
	if err != nil {
		return "", "", append(errs, err.Error())
	}
	errs = append(errs, verrs...)
	if s := oci.FindFile(files, driverpack.SchemaFile); s == nil {
		errs = append(errs, "팩에 "+driverpack.SchemaFile+" 이 없다 (D-4 필수)")
	} else if pe := connschema.ProfileErrors(s); len(pe) > 0 {
		errs = append(errs, pe...)
	}
	return name, version, errs
}

// pushPack 은 팩을 {repoPrefix}{name}:{version} 으로 올리고 드라이버 서명 키로 서명한다 (명령 링크도 같은 키, D-7).
// version 태그는 바꾸지 않는다: 이미 다른 내용이 있으면 거부한다. --ring 이면 ring 태그를 이 다이제스트로 옮긴다.
func pushPack(ctx context.Context, c *oci.Client, k packKind, dir, file, registry, key, ring string, noSign, noValidate bool) {
	if registry == "" || (dir == "") == (file == "") {
		die("--registry 와 --dir 또는 --file 중 하나가 필요하다")
	}
	var tgz []byte
	var err error
	if dir != "" {
		tgz, err = oci.PackDir(dir)
	} else {
		tgz, err = os.ReadFile(file)
	}
	if err != nil {
		die("%v", err)
	}
	files, err := oci.ReadBundle(tgz)
	if err != nil {
		die("%v", err)
	}
	name, version, errs := checkPackFiles(k, files, "", "")
	if len(errs) > 0 {
		for _, e := range errs {
			fmt.Fprintln(os.Stderr, "검사:", e)
		}
		if !noValidate || name == "" {
			die("%s 팩 검사 실패 %d건 (엣지가 거부한다). 시험용이면 --no-validate", k.what, len(errs))
		}
		if k.strict != nil {
			if se := k.strict(oci.FindFile(files, k.manifest)); len(se) > 0 {
				die("%s 팩의 검수 규칙 위반은 --no-validate 로도 게시할 수 없다: %s", k.what, strings.Join(se, "; "))
			}
		}
	}
	if !driverpack.IsName(name) {
		die("팩 이름이 맞지 않는다: %s", name)
	}
	repo := k.repoPrefix + name
	ref := oci.Ref{Registry: registry, Repo: repo, Tag: version}
	digest, err := oci.PushArtifactConfig(ctx, c, ref, k.artifactType, k.layerType, k.title, tgz, nil, true)
	if err != nil {
		die("push: %v", err)
	}
	if !noSign {
		if key == "" {
			die("--key 가 필요하다 (또는 --no-sign)")
		}
		pk, err := oci.LoadPrivateKey(key)
		if err != nil {
			die("key: %v", err)
		}
		if err := oci.Sign(ctx, c, registry, repo, digest, pk); err != nil {
			die("sign: %v", err)
		}
	}
	if ring != "" {
		body, _, err := c.GetManifest(ctx, registry, repo, digest)
		if err != nil {
			die("%v", err)
		}
		if _, err := c.PutManifest(ctx, registry, repo, ring, body); err != nil {
			die("ring 태그: %v", err)
		}
	}
	fmt.Printf("%s@%s\n", registry+"/"+repo, digest)
	fmt.Fprintf(os.Stderr, "pushed %s:%s (%s, signed=%v, ring=%s)\n", repo, version, digest, !noSign, ring)
}

// verifyPack 은 서명(드라이버 키)·종류(저장소·artifactType·layer·매니페스트)·매니페스트·스키마를 검사한다.
func verifyPack(ctx context.Context, c *oci.Client, k packKind, refS, pub, ver string) {
	if refS == "" || pub == "" {
		die("--ref 와 --pub 가 필요하다")
	}
	ref, err := oci.ParseRef(refS)
	if err != nil {
		die("%v", err)
	}
	if !strings.HasPrefix(ref.Repo, k.repoPrefix) {
		die("%s 팩의 저장소는 %s{name} 이어야 한다: %s", k.what, k.repoPrefix, ref.Repo)
	}
	pubs, err := oci.LoadPublicKeys(pub)
	if err != nil {
		die("pub: %v", err)
	}
	digest, err := c.Resolve(ctx, ref)
	if err != nil {
		die("%v", err)
	}
	if err := oci.Verify(ctx, c, ref.Registry, ref.Repo, digest, pubs); err != nil {
		die("%v", err)
	}
	tgz, err := oci.FetchArtifact(ctx, c, ref.Registry, ref.Repo, digest, k.artifactType, k.layerType, k.maxBytes)
	if err != nil {
		die("%s 팩이 아니다: %v", k.what, err)
	}
	files, err := oci.ReadBundle(tgz)
	if err != nil {
		die("%v", err)
	}
	name, version, errs := checkPackFiles(k, files, strings.TrimPrefix(ref.Repo, k.repoPrefix), ver)
	if len(errs) > 0 {
		die("%s 팩 검사 실패: %s", k.what, strings.Join(errs, "; "))
	}
	fmt.Printf("OK %s@%s %s %s\n", ref.Registry+"/"+ref.Repo, digest, name, version)
}

// migrateConfig 는 iiot/v1 엣지 설정을 iiot/v2 로 바꾼다 (계약 EdgeConfigMigrator 와 같은 규칙, D-1a).
// 문제(사람이 고칠 곳)가 있으면 표준 오류에 적고 결과는 그대로 쓴 뒤 종료 코드 3.
func migrateConfig(file, out string) {
	if file == "" {
		die("--file 이 필요하다")
	}
	data, err := os.ReadFile(file)
	if err != nil {
		die("%v", err)
	}
	r := edgeconfig.MigrateV1ToV2(data)
	if !r.Changed && !r.OK() {
		die("변환 실패: %s", strings.Join(r.Problems, "; "))
	}
	if !r.Changed {
		fmt.Fprintln(os.Stderr, "이미 iiot/v2 다. 그대로 둔다.")
	}
	if out == "" {
		os.Stdout.Write(r.YAML)
	} else if err := os.WriteFile(out, r.YAML, 0o644); err != nil {
		die("%v", err)
	}
	for _, p := range r.Problems {
		fmt.Fprintln(os.Stderr, "고칠 곳:", p)
	}
	if !r.OK() {
		os.Exit(3)
	}
	if errs := edgeconfig.Check(r.YAML, "", nil); len(errs) > 0 {
		for _, e := range errs {
			fmt.Fprintln(os.Stderr, "검증:", e)
		}
		os.Exit(3)
	}
}

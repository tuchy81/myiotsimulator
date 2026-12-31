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

	"github.com/myiot/iiot-agent/internal/driverpack"
	"github.com/myiot/iiot-agent/internal/edgeconfig"
	"github.com/myiot/iiot-agent/internal/oci"
	"github.com/myiot/iiot-agent/internal/policy"
)

const usage = `bundlectl — IIoT 번들 도구 (CONVENTIONS §8)

  bundlectl push-bundle --dir <번들 디렉터리> --ref <registry>/iiot/edge-bundle:<ring> --key cosign.key [--plain-http] [--no-sign] [--no-policy]
  bundlectl push-config --file edge-config.yaml --ref <registry>/iiot/edge-config/<edge>:current --key cosign.key [--plain-http] [--no-sign] [--no-validate]
  bundlectl verify --ref <ref> --pub cosign.pub [--plain-http]
  bundlectl policy --compose compose.yaml [--drivers compose.drivers.yaml]   # R1–R12 (합친 결과), 위반이면 종료 코드 1
  bundlectl push-driver (--dir <팩 디렉터리> | --file driver.tar.gz) --registry <host> --key driver-sign.key [--ring ring-5] [--plain-http] [--no-sign] [--no-validate]
  bundlectl verify-driver --ref <registry>/iiot/edge-driver/<name>:<tag> --pub driver-sign.pub [--plain-http] [--host-ver 2.0.0]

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
	noValidate := fs.Bool("no-validate", false, "push-config 에서 스키마 검증을 건너뛴다 (시험용)")
	compose := fs.String("compose", "", "compose.yaml")
	drivers := fs.String("drivers", "", "policy: 함께 검사할 render/compose.drivers.yaml")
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
			ec, err := edgeconfig.Parse(data)
			if err != nil {
				die("%v", err)
			}
			if errs := edgeconfig.Validate(ec, ""); len(errs) > 0 {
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
		pushDriver(ctx, client(*plain), *dir, *file, *registry, *key, *ring, *noSign, *noValidate)
	case "verify-driver":
		verifyDriver(ctx, client(*plain), *refS, *pub, *hostVer)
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

// pushDriver 는 드라이버 팩을 iiot/edge-driver/{name}:{version} 으로 올리고 드라이버 서명 키로 서명한다 (INTERFACES §1.1).
// version 태그는 바꾸지 않는다: 이미 다른 내용이 있으면 거부한다. --ring 이면 ring 태그를 이 다이제스트로 옮긴다.
func pushDriver(ctx context.Context, c *oci.Client, dir, file, registry, key, ring string, noSign, noValidate bool) {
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
	raw := oci.FindFile(files, driverpack.File)
	if raw == nil {
		die("팩에 driver.yaml 이 없다")
	}
	m, err := driverpack.Parse(raw)
	if err != nil {
		die("%v", err)
	}
	if errs := driverpack.Validate(m, "", ""); len(errs) > 0 && !noValidate {
		die("driver.yaml 검사 실패: %s", strings.Join(errs, "; "))
	}
	if !driverpack.IsName(m.Name) {
		die("드라이버 이름이 맞지 않는다: %s", m.Name)
	}
	repo := driverpack.Repo(m.Name)
	ref := oci.Ref{Registry: registry, Repo: repo, Tag: m.Version}
	digest, err := oci.PushArtifactConfig(ctx, c, ref, driverpack.ArtifactType, driverpack.LayerType, "driver.tar.gz", tgz, nil, true)
	if err != nil {
		die("push: %v", err)
	}
	if !noSign {
		if key == "" {
			die("--key 가 필요하다 (또는 --no-sign)")
		}
		k, err := oci.LoadPrivateKey(key)
		if err != nil {
			die("key: %v", err)
		}
		if err := oci.Sign(ctx, c, registry, repo, digest, k); err != nil {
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
	fmt.Fprintf(os.Stderr, "pushed %s:%s (%s, signed=%v, ring=%s)\n", repo, m.Version, digest, !noSign, ring)
}

// verifyDriver 는 드라이버 서명(드라이버 키)과 driver.yaml 을 검사한다.
func verifyDriver(ctx context.Context, c *oci.Client, refS, pub, hostVer string) {
	if refS == "" || pub == "" {
		die("--ref 와 --pub 가 필요하다")
	}
	ref, err := oci.ParseRef(refS)
	if err != nil {
		die("%v", err)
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
	tgz, err := oci.FetchArtifact(ctx, c, ref.Registry, ref.Repo, digest, driverpack.ArtifactType, driverpack.LayerType, driverpack.MaxPackBytes)
	if err != nil {
		die("%v", err)
	}
	files, err := oci.ReadBundle(tgz)
	if err != nil {
		die("%v", err)
	}
	m, err := driverpack.Parse(oci.FindFile(files, driverpack.File))
	if err != nil {
		die("%v", err)
	}
	name := strings.TrimPrefix(ref.Repo, driverpack.RepoPrefix)
	if errs := driverpack.Validate(m, name, hostVer); len(errs) > 0 {
		die("driver.yaml 검사 실패: %s", strings.Join(errs, "; "))
	}
	fmt.Printf("OK %s@%s %s %s\n", ref.Registry+"/"+ref.Repo, digest, m.Name, m.Version)
}

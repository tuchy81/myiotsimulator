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

	"github.com/myiot/iiot-agent/internal/edgeconfig"
	"github.com/myiot/iiot-agent/internal/oci"
	"github.com/myiot/iiot-agent/internal/policy"
)

const usage = `bundlectl — IIoT 번들 도구 (CONVENTIONS §8)

  bundlectl push-bundle --dir <번들 디렉터리> --ref <registry>/iiot/edge-bundle:<ring> --key cosign.key [--plain-http] [--no-sign] [--no-policy]
  bundlectl push-config --file edge-config.yaml --ref <registry>/iiot/edge-config/<edge>:current --key cosign.key [--plain-http] [--no-sign] [--no-validate]
  bundlectl verify --ref <ref> --pub cosign.pub [--plain-http]
  bundlectl policy --compose compose.yaml          # R1–R11, 위반이면 종료 코드 1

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
	case "policy":
		if *compose == "" {
			die("--compose 가 필요하다")
		}
		comp, err := os.ReadFile(*compose)
		if err != nil {
			die("%v", err)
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

package oci_test

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"os"
	"path/filepath"
	"testing"

	"github.com/myiot/iiot-agent/internal/oci"
	"github.com/myiot/iiot-agent/internal/oci/ocitest"
)

func key(t *testing.T) *ecdsa.PrivateKey {
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return k
}

func TestParseRefLowercasesRepo(t *testing.T) {
	r, err := oci.ParseRef("harbor.p03.local:5000/iiot/edge-config/WELD-EDGE-012:current")
	if err != nil {
		t.Fatal(err)
	}
	if r.Registry != "harbor.p03.local:5000" || r.Repo != "iiot/edge-config/weld-edge-012" || r.Tag != "current" {
		t.Fatalf("%+v", r)
	}
	if oci.ConfigRepo("WELD-EDGE-012") != r.Repo {
		t.Fatal("ConfigRepo mismatch")
	}
	if _, err := oci.ParseRef("nohost"); err == nil {
		t.Fatal("want error")
	}
	d, _ := oci.ParseRef("h/r@sha256:abc")
	if d.Digest != "sha256:abc" {
		t.Fatalf("%+v", d)
	}
}

func TestPushSignVerify(t *testing.T) {
	reg := ocitest.New()
	defer reg.Close()
	ctx := context.Background()
	c := &oci.Client{PlainHTTP: true}
	ref := oci.Ref{Registry: reg.Host(), Repo: oci.BundleRepo, Tag: "ring-25"}
	k, other := key(t), key(t)

	digest, err := oci.PushArtifact(ctx, c, ref, oci.ArtifactBundle, oci.MediaBundleLayer, "bundle.tar.gz", []byte("data"))
	if err != nil {
		t.Fatal(err)
	}
	// 서명 없음 → SignatureError
	err = oci.Verify(ctx, c, ref.Registry, ref.Repo, digest, []*ecdsa.PublicKey{&k.PublicKey})
	if !oci.IsSignatureError(err) {
		t.Fatalf("unsigned: want SignatureError, got %v", err)
	}
	if err := oci.Sign(ctx, c, ref.Registry, ref.Repo, digest, k); err != nil {
		t.Fatal(err)
	}
	if err := oci.Verify(ctx, c, ref.Registry, ref.Repo, digest, []*ecdsa.PublicKey{&k.PublicKey}); err != nil {
		t.Fatalf("verify: %v", err)
	}
	// 키 교체: 여러 키 가운데 하나만 맞아도 된다
	if err := oci.Verify(ctx, c, ref.Registry, ref.Repo, digest, []*ecdsa.PublicKey{&other.PublicKey, &k.PublicKey}); err != nil {
		t.Fatalf("verify with 2 keys: %v", err)
	}
	// 다른 키 → 거부
	if err := oci.Verify(ctx, c, ref.Registry, ref.Repo, digest, []*ecdsa.PublicKey{&other.PublicKey}); !oci.IsSignatureError(err) {
		t.Fatalf("wrong key: want SignatureError, got %v", err)
	}
	// 받기: 형식 확인
	got, err := oci.FetchArtifact(ctx, c, ref.Registry, ref.Repo, digest, oci.ArtifactBundle, oci.MediaBundleLayer, 1024)
	if err != nil || string(got) != "data" {
		t.Fatalf("fetch: %v %q", err, got)
	}
	if _, err := oci.FetchArtifact(ctx, c, ref.Registry, ref.Repo, digest, oci.ArtifactConfig, oci.MediaConfigLayer, 1024); err == nil {
		t.Fatal("wrong artifactType must fail")
	}
	d2, err := c.Resolve(ctx, ref)
	if err != nil || d2 != digest {
		t.Fatalf("resolve: %v %s", err, d2)
	}
	reg.SetDown(true)
	if _, err := c.Resolve(ctx, ref); !oci.IsUnreachable(err) {
		t.Fatalf("want unreachable, got %v", err)
	}
}

func TestVerifyPayload(t *testing.T) {
	k := key(t)
	digest := "sha256:" + "ab12" + "0000000000000000000000000000000000000000000000000000000000000000"[4:]
	payload := oci.Payload("harbor.p03.local/iiot/edge-bundle", "x", digest)
	payload = oci.Payload("harbor.p03.local", "iiot/edge-bundle", digest)
	want := `{"critical":{"identity":{"docker-reference":"harbor.p03.local/iiot/edge-bundle"},"image":{"docker-manifest-digest":"` + digest + `"},"type":"cosign container image signature"},"optional":null}`
	if string(payload) != want {
		t.Fatalf("payload format:\n%s\n%s", payload, want)
	}
	h := sha256.Sum256(payload)
	sig, _ := ecdsa.SignASN1(rand.Reader, k, h[:])
	pubs := []*ecdsa.PublicKey{&k.PublicKey}
	if err := oci.VerifyPayload(payload, sig, digest, pubs); err != nil {
		t.Fatal(err)
	}
	// 서명은 맞지만 다른 다이제스트를 가리키는 payload (다른 번들의 서명을 옮겨 붙임)
	if err := oci.VerifyPayload(payload, sig, "sha256:ffff", pubs); err == nil {
		t.Fatal("digest mismatch must fail")
	}
	// payload 변조
	bad := append([]byte{}, payload...)
	bad[len(bad)-2] = 'x'
	if err := oci.VerifyPayload(bad, sig, digest, pubs); err == nil {
		t.Fatal("tampered payload must fail")
	}
}

func TestPackReadBundle(t *testing.T) {
	dir := t.TempDir()
	os.MkdirAll(filepath.Join(dir, "config", "uplink"), 0o755)
	os.MkdirAll(filepath.Join(dir, "render"), 0o755)
	os.WriteFile(filepath.Join(dir, "compose.yaml"), []byte("services: {}\n"), 0o644)
	os.WriteFile(filepath.Join(dir, "config", "uplink", "a.yml"), []byte("a: 1\n"), 0o644)
	os.WriteFile(filepath.Join(dir, "render", ".env"), []byte("X=1\n"), 0o644)
	a, err := oci.PackDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	b, _ := oci.PackDir(dir)
	if oci.DigestOf(a) != oci.DigestOf(b) {
		t.Fatal("PackDir must be reproducible")
	}
	files, err := oci.ReadBundle(a)
	if err != nil {
		t.Fatal(err)
	}
	if string(oci.FindFile(files, "config/uplink/a.yml")) != "a: 1\n" || oci.FindFile(files, "render/.env") != nil {
		t.Fatalf("unexpected content: %+v", files)
	}
	out := filepath.Join(t.TempDir(), "rel")
	if err := oci.WriteBundle(files, out); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(out, "compose.yaml")); err != nil {
		t.Fatal(err)
	}
}

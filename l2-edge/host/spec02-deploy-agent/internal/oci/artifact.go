package oci

import (
	"archive/tar"
	"bytes"
	"compress/gzip"
	"context"
	"crypto/ecdsa"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"
)

// PushArtifact 는 layer 1개짜리 아티팩트를 올리고 manifest 다이제스트를 돌려준다 (CONVENTIONS §8).
func PushArtifact(ctx context.Context, c *Client, r Ref, artifactType, layerType, title string, data []byte) (string, error) {
	cfg, err := c.PushBlob(ctx, r.Registry, r.Repo, MediaEmpty, []byte("{}"))
	if err != nil {
		return "", err
	}
	layer, err := c.PushBlob(ctx, r.Registry, r.Repo, layerType, data)
	if err != nil {
		return "", err
	}
	layer.Annotations = map[string]string{AnnotationTitle: title}
	m := Manifest{SchemaVersion: 2, MediaType: MediaManifest, ArtifactType: artifactType, Config: cfg, Layers: []Descriptor{layer}}
	body, _ := json.Marshal(m)
	return c.PutManifest(ctx, r.Registry, r.Repo, r.Tag, body)
}

// PushArtifactConfig 는 PushArtifact 와 같고 config 블롭(nil 이면 빈 JSON)을 줄 수 있다.
// immutable 이면 태그에 이미 다른 manifest 가 있을 때 거부한다 (드라이버 팩의 version 태그는 바꾸지 않는다).
func PushArtifactConfig(ctx context.Context, c *Client, r Ref, artifactType, layerType, title string, data, config []byte, immutable bool) (string, error) {
	cfgType := MediaEmpty
	if config == nil {
		config = []byte("{}")
	} else {
		cfgType = "application/vnd.iiot.edge.driver.config.v1+yaml"
	}
	cfg, err := c.PushBlob(ctx, r.Registry, r.Repo, cfgType, config)
	if err != nil {
		return "", err
	}
	layer, err := c.PushBlob(ctx, r.Registry, r.Repo, layerType, data)
	if err != nil {
		return "", err
	}
	layer.Annotations = map[string]string{AnnotationTitle: title}
	m := Manifest{SchemaVersion: 2, MediaType: MediaManifest, ArtifactType: artifactType, Config: cfg, Layers: []Descriptor{layer}}
	body, _ := json.Marshal(m)
	if immutable {
		if old, err := c.Resolve(ctx, r); err == nil && old != DigestOf(body) {
			return "", fmt.Errorf("tag %s already points to %s (version tags are immutable)", r.Tag, old)
		}
	}
	return c.PutManifest(ctx, r.Registry, r.Repo, r.Tag, body)
}

// FetchArtifact 는 다이제스트로 manifest 를 받아 형식을 확인하고 layer 내용을 돌려준다.
// 서명 검증(Verify)을 먼저 통과한 다이제스트에만 부른다.
func FetchArtifact(ctx context.Context, c *Client, registry, repo, digest, artifactType, layerType string, max int64) ([]byte, error) {
	body, _, err := c.GetManifest(ctx, registry, repo, digest)
	if err != nil {
		return nil, err
	}
	var m Manifest
	if err := json.Unmarshal(body, &m); err != nil {
		return nil, fmt.Errorf("manifest: %w", err)
	}
	if m.ArtifactType != artifactType {
		return nil, fmt.Errorf("artifactType %q, want %q", m.ArtifactType, artifactType)
	}
	if len(m.Layers) != 1 || m.Layers[0].MediaType != layerType {
		return nil, fmt.Errorf("artifact must have exactly one layer of type %s", layerType)
	}
	if m.Layers[0].Size > max {
		return nil, fmt.Errorf("layer too large (%d bytes)", m.Layers[0].Size)
	}
	return c.GetBlob(ctx, registry, repo, m.Layers[0].Digest, max)
}

// ---- 서명 (cosign 공개키 방식과 호환되는 정적 키 서명) ----

func SigTag(digest string) string { return strings.Replace(digest, ":", "-", 1) + ".sig" }

type simpleSigning struct {
	Critical struct {
		Identity struct {
			DockerReference string `json:"docker-reference"`
		} `json:"identity"`
		Image struct {
			DockerManifestDigest string `json:"docker-manifest-digest"`
		} `json:"image"`
		Type string `json:"type"`
	} `json:"critical"`
	Optional map[string]interface{} `json:"optional"`
}

// Payload 는 simple signing payload 바이트를 만든다. 키 순서는 cosign 과 같다.
func Payload(registry, repo, digest string) []byte {
	return []byte(fmt.Sprintf(`{"critical":{"identity":{"docker-reference":%q},"image":{"docker-manifest-digest":%q},"type":"cosign container image signature"},"optional":null}`,
		registry+"/"+repo, digest))
}

// Sign 은 digest 에 대한 서명 manifest 를 태그 sha256-<hex>.sig 로 올린다.
func Sign(ctx context.Context, c *Client, registry, repo, digest string, key *ecdsa.PrivateKey) error {
	payload := Payload(registry, repo, digest)
	h := sha256.Sum256(payload)
	sig, err := ecdsa.SignASN1(rand.Reader, key, h[:])
	if err != nil {
		return err
	}
	cfgBody := []byte(`{"architecture":"","os":"","config":{},"rootfs":{"type":"layers","diff_ids":[]}}`)
	cfg, err := c.PushBlob(ctx, registry, repo, MediaImageConfig, cfgBody)
	if err != nil {
		return err
	}
	layer, err := c.PushBlob(ctx, registry, repo, MediaSimpleSign, payload)
	if err != nil {
		return err
	}
	layer.Annotations = map[string]string{AnnotationCosign: base64.StdEncoding.EncodeToString(sig)}
	m := Manifest{SchemaVersion: 2, MediaType: MediaManifest, Config: cfg, Layers: []Descriptor{layer}}
	body, _ := json.Marshal(m)
	_, err = c.PutManifest(ctx, registry, repo, SigTag(digest), body)
	return err
}

// SignatureError 는 서명이 없거나 맞지 않는 경우다. 이 번들은 풀지 않는다 (스펙 02 §7).
type SignatureError struct{ Msg string }

func (e *SignatureError) Error() string { return "signature verification failed: " + e.Msg }

func IsSignatureError(err error) bool {
	var s *SignatureError
	return errors.As(err, &s)
}

// Verify 는 서명 태그를 받아 payload 의 다이제스트와 서명을 확인한다. 서명 layer 가 여럿이면 하나만 통과해도 된다.
func Verify(ctx context.Context, c *Client, registry, repo, digest string, pubs []*ecdsa.PublicKey) error {
	if len(pubs) == 0 {
		return &SignatureError{"no trusted public key"}
	}
	body, _, err := c.GetManifest(ctx, registry, repo, SigTag(digest))
	if errors.Is(err, ErrNotFound) {
		return &SignatureError{"no signature for " + digest}
	}
	if err != nil {
		return err
	}
	var m Manifest
	if err := json.Unmarshal(body, &m); err != nil {
		return &SignatureError{"bad signature manifest"}
	}
	last := "no signature layer"
	for _, l := range m.Layers {
		if l.MediaType != MediaSimpleSign {
			continue
		}
		sig, err := base64.StdEncoding.DecodeString(l.Annotations[AnnotationCosign])
		if err != nil || len(sig) == 0 {
			last = "missing signature annotation"
			continue
		}
		payload, err := c.GetBlob(ctx, registry, repo, l.Digest, 64<<10)
		if err != nil {
			if IsUnreachable(err) {
				return err
			}
			last = err.Error()
			continue
		}
		if err := VerifyPayload(payload, sig, digest, pubs); err != nil {
			last = err.Error()
			continue
		}
		return nil
	}
	return &SignatureError{last}
}

// VerifyPayload 는 payload 가 digest 를 가리키고 서명이 pubs 중 하나로 검증되는지 본다.
func VerifyPayload(payload, sig []byte, digest string, pubs []*ecdsa.PublicKey) error {
	var p simpleSigning
	if err := json.Unmarshal(payload, &p); err != nil {
		return fmt.Errorf("bad payload: %v", err)
	}
	if p.Critical.Image.DockerManifestDigest != digest {
		return fmt.Errorf("payload digest %s does not match %s", p.Critical.Image.DockerManifestDigest, digest)
	}
	h := sha256.Sum256(payload)
	for _, pub := range pubs {
		if ecdsa.VerifyASN1(pub, h[:], sig) {
			return nil
		}
	}
	return fmt.Errorf("signature does not match any trusted key")
}

// LoadPublicKeys 는 cosign.pub (SPKI PEM, 여러 블록 가능) 를 읽는다.
func LoadPublicKeys(path string) ([]*ecdsa.PublicKey, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	return ParsePublicKeys(b)
}

func ParsePublicKeys(b []byte) ([]*ecdsa.PublicKey, error) {
	var out []*ecdsa.PublicKey
	for {
		var blk *pem.Block
		blk, b = pem.Decode(b)
		if blk == nil {
			break
		}
		k, err := x509.ParsePKIXPublicKey(blk.Bytes)
		if err != nil {
			return nil, err
		}
		ek, ok := k.(*ecdsa.PublicKey)
		if !ok {
			return nil, fmt.Errorf("public key is not ECDSA")
		}
		out = append(out, ek)
	}
	if len(out) == 0 {
		return nil, fmt.Errorf("no public key found")
	}
	return out, nil
}

// LoadPrivateKey 는 암호 없는 PKCS#8 (또는 SEC1) PEM ECDSA 키를 읽는다.
func LoadPrivateKey(path string) (*ecdsa.PrivateKey, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	blk, _ := pem.Decode(b)
	if blk == nil {
		return nil, fmt.Errorf("%s: no PEM block", path)
	}
	if k, err := x509.ParsePKCS8PrivateKey(blk.Bytes); err == nil {
		if ek, ok := k.(*ecdsa.PrivateKey); ok {
			return ek, nil
		}
		return nil, fmt.Errorf("%s: not an ECDSA key", path)
	}
	return x509.ParseECPrivateKey(blk.Bytes)
}

// ---- 번들 tar.gz ----

const (
	MaxBundleBytes   = 64 << 20
	MaxConfigBytes   = 4 << 20
	maxBundleFiles   = 2000
	maxUnpackedBytes = 256 << 20
)

// PackDir 는 번들 디렉터리를 재현 가능한 tar.gz 로 묶는다 (이름순, mtime 0). render/ 는 넣지 않는다.
func PackDir(dir string) ([]byte, error) {
	var files []string
	err := filepath.Walk(dir, func(p string, info os.FileInfo, err error) error {
		if err != nil {
			return err
		}
		rel, _ := filepath.Rel(dir, p)
		if rel == "." {
			return nil
		}
		if rel == "render" && info.IsDir() {
			return filepath.SkipDir
		}
		if !info.IsDir() && !info.Mode().IsRegular() {
			return fmt.Errorf("%s: only regular files and directories are allowed in a bundle", rel)
		}
		files = append(files, rel)
		return nil
	})
	if err != nil {
		return nil, err
	}
	sort.Strings(files)
	var buf bytes.Buffer
	gz, _ := gzip.NewWriterLevel(&buf, gzip.BestCompression)
	gz.ModTime = time.Time{}
	tw := tar.NewWriter(gz)
	for _, rel := range files {
		p := filepath.Join(dir, rel)
		info, err := os.Stat(p)
		if err != nil {
			return nil, err
		}
		h := &tar.Header{Name: filepath.ToSlash(rel), ModTime: time.Unix(0, 0), Format: tar.FormatPAX}
		if info.IsDir() {
			h.Typeflag, h.Name, h.Mode = tar.TypeDir, h.Name+"/", 0o755
			if err := tw.WriteHeader(h); err != nil {
				return nil, err
			}
			continue
		}
		data, err := os.ReadFile(p)
		if err != nil {
			return nil, err
		}
		h.Typeflag, h.Size, h.Mode = tar.TypeReg, int64(len(data)), 0o644
		if info.Mode()&0o111 != 0 {
			h.Mode = 0o755
		}
		if err := tw.WriteHeader(h); err != nil {
			return nil, err
		}
		if _, err := tw.Write(data); err != nil {
			return nil, err
		}
	}
	if err := tw.Close(); err != nil {
		return nil, err
	}
	if err := gz.Close(); err != nil {
		return nil, err
	}
	return buf.Bytes(), nil
}

// BundleFile 은 메모리에 읽은 번들 항목이다.
type BundleFile struct {
	Name string
	Dir  bool
	Mode os.FileMode
	Data []byte
}

// ReadBundle 은 tar.gz 를 메모리에 읽는다. 디스크에 풀기 전에 정책을 볼 수 있게 한다.
// 절대 경로, "..", 링크, 장치 파일은 거부한다.
func ReadBundle(tgz []byte) ([]BundleFile, error) {
	gz, err := gzip.NewReader(bytes.NewReader(tgz))
	if err != nil {
		return nil, fmt.Errorf("bundle: %w", err)
	}
	tr := tar.NewReader(gz)
	var out []BundleFile
	var total int64
	for {
		h, err := tr.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			return nil, fmt.Errorf("bundle: %w", err)
		}
		name := filepath.Clean(filepath.FromSlash(h.Name))
		if name == "." {
			continue
		}
		if filepath.IsAbs(name) || name == ".." || strings.HasPrefix(name, ".."+string(filepath.Separator)) {
			return nil, fmt.Errorf("bundle: unsafe path %q", h.Name)
		}
		if name == "render" || strings.HasPrefix(name, "render"+string(filepath.Separator)) {
			return nil, fmt.Errorf("bundle: render/ is reserved for the agent")
		}
		if len(out) >= maxBundleFiles {
			return nil, fmt.Errorf("bundle: too many files")
		}
		switch h.Typeflag {
		case tar.TypeDir:
			out = append(out, BundleFile{Name: name, Dir: true, Mode: 0o755})
		case tar.TypeReg:
			total += h.Size
			if total > maxUnpackedBytes {
				return nil, fmt.Errorf("bundle: unpacked size too large")
			}
			data, err := io.ReadAll(io.LimitReader(tr, h.Size+1))
			if err != nil {
				return nil, fmt.Errorf("bundle: %w", err)
			}
			mode := os.FileMode(0o644)
			if h.Mode&0o111 != 0 {
				mode = 0o755
			}
			out = append(out, BundleFile{Name: name, Mode: mode, Data: data})
		default:
			return nil, fmt.Errorf("bundle: %q: links and special files are not allowed", h.Name)
		}
	}
	return out, nil
}

func FindFile(files []BundleFile, name string) []byte {
	for _, f := range files {
		if !f.Dir && f.Name == name {
			return f.Data
		}
	}
	return nil
}

// WriteBundle 은 files 를 dir 에 쓴다. dir 은 새 디렉터리여야 한다.
func WriteBundle(files []BundleFile, dir string) error {
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	for _, f := range files {
		p := filepath.Join(dir, f.Name)
		if f.Dir {
			if err := os.MkdirAll(p, 0o755); err != nil {
				return err
			}
			continue
		}
		if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
			return err
		}
		if err := os.WriteFile(p, f.Data, f.Mode); err != nil {
			return err
		}
	}
	return nil
}

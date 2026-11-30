// Package oci 는 OCI Distribution API 클라이언트와 번들 아티팩트·서명 형식 (CONVENTIONS §8) 이다.
// 의존성을 줄이려고 ORAS 대신 Distribution API 를 직접 부른다 (필요한 것은 manifest/blob 의 GET·PUT 뿐이다).
package oci

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
)

const (
	MediaManifest    = "application/vnd.oci.image.manifest.v1+json"
	MediaEmpty       = "application/vnd.oci.empty.v1+json"
	MediaImageConfig = "application/vnd.oci.image.config.v1+json"
	MediaBundleLayer = "application/vnd.iiot.edge.bundle.layer.v1.tar+gzip"
	MediaConfigLayer = "application/vnd.iiot.edge.config.layer.v1+yaml"
	MediaSimpleSign  = "application/vnd.dev.cosign.simplesigning.v1+json"
	ArtifactBundle   = "application/vnd.iiot.edge.bundle.v1"
	ArtifactConfig   = "application/vnd.iiot.edge.config.v1"
	BundleRepo       = "iiot/edge-bundle"
	ConfigRepoPrefix = "iiot/edge-config/"
	ConfigTag        = "current"
	AnnotationTitle  = "org.opencontainers.image.title"
	AnnotationCosign = "dev.cosignproject.cosign/signature"
	maxManifestBytes = 4 << 20
)

var ErrNotFound = errors.New("not found in registry")

// UnreachableError 는 레지스트리에 닿지 않는 경우다 (연결 실패, 5xx). 스펙 02 §6.2-4.
type UnreachableError struct{ Err error }

func (e *UnreachableError) Error() string { return "registry unreachable: " + e.Err.Error() }
func (e *UnreachableError) Unwrap() error { return e.Err }

func IsUnreachable(err error) bool {
	var u *UnreachableError
	return errors.As(err, &u)
}

// ConfigRepo 는 엣지 설정 번들 저장소 이름이다.
// OCI 저장소 이름은 소문자만 허용하므로 (registry:2, Harbor 모두 대문자를 거부) 엣지 ID 를 소문자로 바꾼다.
func ConfigRepo(edgeNodeID string) string { return ConfigRepoPrefix + strings.ToLower(edgeNodeID) }

type Ref struct {
	Registry string
	Repo     string
	Tag      string
	Digest   string
}

func (r Ref) Reference() string {
	if r.Digest != "" {
		return r.Digest
	}
	return r.Tag
}

func (r Ref) String() string {
	if r.Digest != "" {
		return r.Registry + "/" + r.Repo + "@" + r.Digest
	}
	return r.Registry + "/" + r.Repo + ":" + r.Tag
}

// ParseRef 는 <registry>/<repo>:<tag> 또는 <registry>/<repo>@sha256:<hex> 를 읽는다. 저장소 이름은 소문자로 바꾼다.
func ParseRef(s string) (Ref, error) {
	var r Ref
	i := strings.Index(s, "/")
	if i <= 0 {
		return r, fmt.Errorf("invalid reference %q: want <registry>/<repo>:<tag>", s)
	}
	r.Registry = s[:i]
	rest := s[i+1:]
	if j := strings.Index(rest, "@"); j >= 0 {
		r.Repo, r.Digest = rest[:j], rest[j+1:]
	} else if j := strings.LastIndex(rest, ":"); j >= 0 {
		r.Repo, r.Tag = rest[:j], rest[j+1:]
	} else {
		return r, fmt.Errorf("invalid reference %q: tag or digest required", s)
	}
	r.Repo = strings.ToLower(r.Repo)
	if r.Repo == "" || r.Reference() == "" {
		return r, fmt.Errorf("invalid reference %q", s)
	}
	return r, nil
}

type Descriptor struct {
	MediaType   string            `json:"mediaType"`
	Digest      string            `json:"digest"`
	Size        int64             `json:"size"`
	Annotations map[string]string `json:"annotations,omitempty"`
}

type Manifest struct {
	SchemaVersion int               `json:"schemaVersion"`
	MediaType     string            `json:"mediaType"`
	ArtifactType  string            `json:"artifactType,omitempty"`
	Config        Descriptor        `json:"config"`
	Layers        []Descriptor      `json:"layers"`
	Annotations   map[string]string `json:"annotations,omitempty"`
}

func DigestOf(b []byte) string {
	h := sha256.Sum256(b)
	return "sha256:" + hex.EncodeToString(h[:])
}

type Client struct {
	HTTP      *http.Client
	PlainHTTP bool
	// Username/Password 가 있으면 Basic 인증을 붙인다 (Harbor 로봇 계정용, 선택).
	Username, Password string
}

func (c *Client) base(registry string) string {
	if c.PlainHTTP {
		return "http://" + registry
	}
	return "https://" + registry
}

func (c *Client) do(ctx context.Context, method, u string, hdr map[string]string, body []byte) (*http.Response, error) {
	var rd io.Reader
	if body != nil {
		rd = bytes.NewReader(body)
	}
	req, err := http.NewRequestWithContext(ctx, method, u, rd)
	if err != nil {
		return nil, err
	}
	for k, v := range hdr {
		req.Header.Set(k, v)
	}
	if c.Username != "" {
		req.SetBasicAuth(c.Username, c.Password)
	}
	hc := c.HTTP
	if hc == nil {
		hc = http.DefaultClient
	}
	resp, err := hc.Do(req)
	if err != nil {
		return nil, &UnreachableError{Err: err}
	}
	if resp.StatusCode >= 500 {
		resp.Body.Close()
		return nil, &UnreachableError{Err: fmt.Errorf("%s %s: HTTP %d", method, u, resp.StatusCode)}
	}
	return resp, nil
}

func statusErr(resp *http.Response, what string) error {
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
	if resp.StatusCode == http.StatusNotFound {
		return fmt.Errorf("%s: %w", what, ErrNotFound)
	}
	return fmt.Errorf("%s: HTTP %d %s", what, resp.StatusCode, strings.TrimSpace(string(b)))
}

// GetManifest 는 manifest 본문과 다이제스트(본문에서 계산)를 돌려준다. reference 가 다이제스트면 일치를 확인한다.
func (c *Client) GetManifest(ctx context.Context, registry, repo, reference string) ([]byte, string, error) {
	u := fmt.Sprintf("%s/v2/%s/manifests/%s", c.base(registry), repo, reference)
	resp, err := c.do(ctx, http.MethodGet, u, map[string]string{"Accept": MediaManifest}, nil)
	if err != nil {
		return nil, "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, "", statusErr(resp, "manifest "+repo+":"+reference)
	}
	b, err := io.ReadAll(io.LimitReader(resp.Body, maxManifestBytes+1))
	if err != nil {
		return nil, "", &UnreachableError{Err: err}
	}
	if len(b) > maxManifestBytes {
		return nil, "", fmt.Errorf("manifest too large")
	}
	d := DigestOf(b)
	if strings.HasPrefix(reference, "sha256:") && reference != d {
		return nil, "", fmt.Errorf("manifest digest mismatch: want %s got %s", reference, d)
	}
	return b, d, nil
}

// Resolve 는 태그가 가리키는 manifest 다이제스트를 돌려준다.
func (c *Client) Resolve(ctx context.Context, r Ref) (string, error) {
	if r.Digest != "" {
		return r.Digest, nil
	}
	_, d, err := c.GetManifest(ctx, r.Registry, r.Repo, r.Tag)
	return d, err
}

// GetBlob 은 blob 을 받아 다이제스트를 확인한다. max 바이트를 넘으면 오류.
func (c *Client) GetBlob(ctx context.Context, registry, repo, digest string, max int64) ([]byte, error) {
	u := fmt.Sprintf("%s/v2/%s/blobs/%s", c.base(registry), repo, digest)
	resp, err := c.do(ctx, http.MethodGet, u, nil, nil)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, statusErr(resp, "blob "+digest)
	}
	b, err := io.ReadAll(io.LimitReader(resp.Body, max+1))
	if err != nil {
		return nil, &UnreachableError{Err: err}
	}
	if int64(len(b)) > max {
		return nil, fmt.Errorf("blob %s larger than %d bytes", digest, max)
	}
	if DigestOf(b) != digest {
		return nil, fmt.Errorf("blob digest mismatch for %s", digest)
	}
	return b, nil
}

// PushBlob 은 blob 을 한 번에 올린다 (POST 뒤 PUT).
func (c *Client) PushBlob(ctx context.Context, registry, repo, mediaType string, data []byte) (Descriptor, error) {
	d := Descriptor{MediaType: mediaType, Digest: DigestOf(data), Size: int64(len(data))}
	head, err := c.do(ctx, http.MethodHead, fmt.Sprintf("%s/v2/%s/blobs/%s", c.base(registry), repo, d.Digest), nil, nil)
	if err != nil {
		return d, err
	}
	head.Body.Close()
	if head.StatusCode == http.StatusOK {
		return d, nil
	}
	resp, err := c.do(ctx, http.MethodPost, fmt.Sprintf("%s/v2/%s/blobs/uploads/", c.base(registry), repo), nil, nil)
	if err != nil {
		return d, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusAccepted {
		return d, statusErr(resp, "start upload "+repo)
	}
	loc, err := url.Parse(resp.Header.Get("Location"))
	if err != nil || resp.Header.Get("Location") == "" {
		return d, fmt.Errorf("upload: bad Location header")
	}
	if !loc.IsAbs() {
		b, _ := url.Parse(c.base(registry))
		loc = b.ResolveReference(loc)
	}
	q := loc.Query()
	q.Set("digest", d.Digest)
	loc.RawQuery = q.Encode()
	put, err := c.do(ctx, http.MethodPut, loc.String(), map[string]string{"Content-Type": "application/octet-stream"}, data)
	if err != nil {
		return d, err
	}
	defer put.Body.Close()
	if put.StatusCode != http.StatusCreated {
		return d, statusErr(put, "upload blob")
	}
	return d, nil
}

// PutManifest 는 manifest 를 올리고 다이제스트를 돌려준다.
func (c *Client) PutManifest(ctx context.Context, registry, repo, reference string, body []byte) (string, error) {
	u := fmt.Sprintf("%s/v2/%s/manifests/%s", c.base(registry), repo, reference)
	resp, err := c.do(ctx, http.MethodPut, u, map[string]string{"Content-Type": MediaManifest}, body)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusCreated {
		return "", statusErr(resp, "put manifest "+repo+":"+reference)
	}
	return DigestOf(body), nil
}

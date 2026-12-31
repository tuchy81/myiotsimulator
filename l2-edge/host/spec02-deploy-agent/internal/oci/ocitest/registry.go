// Package ocitest 는 단위 시험용 메모리 OCI 레지스트리다 (Distribution API 의 필요한 부분만).
package ocitest

import (
	"crypto/sha256"
	"encoding/hex"
	"io"
	"net/http"
	"net/http/httptest"
	"regexp"
	"strings"
	"sync"
)

type Registry struct {
	*httptest.Server
	mu        sync.Mutex
	Manifests map[string][]byte // repo + "|" + ref
	Blobs     map[string][]byte // repo + "|" + digest
	Down      bool              // true 면 503
}

var repoRe = regexp.MustCompile(`^[a-z0-9]+([._-][a-z0-9]+)*(/[a-z0-9]+([._-][a-z0-9]+)*)*$`)
var pathRe = regexp.MustCompile(`^/v2/(.+)/(manifests|blobs)/(.*)$`)

func digest(b []byte) string {
	h := sha256.Sum256(b)
	return "sha256:" + hex.EncodeToString(h[:])
}

func New() *Registry {
	r := &Registry{Manifests: map[string][]byte{}, Blobs: map[string][]byte{}}
	r.Server = httptest.NewServer(http.HandlerFunc(r.handle))
	return r
}

// Host 는 "127.0.0.1:port" 다.
func (r *Registry) Host() string { return strings.TrimPrefix(r.URL, "http://") }

func (r *Registry) SetDown(d bool) { r.mu.Lock(); r.Down = d; r.mu.Unlock() }

func (r *Registry) handle(w http.ResponseWriter, req *http.Request) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.Down {
		http.Error(w, "down", http.StatusServiceUnavailable)
		return
	}
	if req.URL.Path == "/v2/" {
		w.WriteHeader(http.StatusOK) // API 버전 확인 (preflight)
		return
	}
	m := pathRe.FindStringSubmatch(req.URL.Path)
	if m == nil {
		http.NotFound(w, req)
		return
	}
	repo, kind, ref := m[1], m[2], m[3]
	if !repoRe.MatchString(repo) { // registry:2 처럼 대문자 저장소 이름을 거부한다
		http.Error(w, "NAME_INVALID", http.StatusBadRequest)
		return
	}
	switch {
	case kind == "manifests" && (req.Method == http.MethodGet || req.Method == http.MethodHead):
		b, ok := r.Manifests[repo+"|"+ref]
		if !ok {
			http.NotFound(w, req)
			return
		}
		w.Header().Set("Docker-Content-Digest", digest(b))
		w.Header().Set("Content-Type", "application/vnd.oci.image.manifest.v1+json")
		if req.Method == http.MethodGet {
			w.Write(b)
		}
	case kind == "manifests" && req.Method == http.MethodPut:
		b, _ := io.ReadAll(req.Body)
		r.Manifests[repo+"|"+ref] = b
		r.Manifests[repo+"|"+digest(b)] = b
		w.WriteHeader(http.StatusCreated)
	case kind == "blobs" && ref == "uploads/" && req.Method == http.MethodPost:
		w.Header().Set("Location", "/v2/"+repo+"/blobs/uploads/u1")
		w.WriteHeader(http.StatusAccepted)
	case kind == "blobs" && strings.HasPrefix(ref, "uploads/") && req.Method == http.MethodPut:
		b, _ := io.ReadAll(req.Body)
		d := req.URL.Query().Get("digest")
		if digest(b) != d {
			http.Error(w, "DIGEST_INVALID", http.StatusBadRequest)
			return
		}
		r.Blobs[repo+"|"+d] = b
		w.WriteHeader(http.StatusCreated)
	case kind == "blobs" && (req.Method == http.MethodGet || req.Method == http.MethodHead):
		b, ok := r.Blobs[repo+"|"+ref]
		if !ok {
			http.NotFound(w, req)
			return
		}
		if req.Method == http.MethodGet {
			w.Write(b)
		}
	default:
		http.Error(w, "unsupported", http.StatusMethodNotAllowed)
	}
}

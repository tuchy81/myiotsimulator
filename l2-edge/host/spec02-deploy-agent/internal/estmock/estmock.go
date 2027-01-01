// Package estmock 은 IF-5 (스펙 00 §7) 와 같은 계약의 모의 EST 서버다. 시험 키트(testkit/mock-est)와 단위 시험이 같이 쓴다.
// 운영에 쓰지 않는다.
package estmock

import (
	"crypto"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"io"
	"log"
	"math/big"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/myiot/iiot-agent/internal/est"
)

type token struct {
	Edge      string
	Expires   time.Time
	Used      bool
	ValidDays float64
}

type Server struct {
	mu        sync.Mutex
	ca        *x509.Certificate
	caKey     crypto.Signer
	edges     map[string]string    // edge → group (등록값)
	tokens    map[string]*token    // 1회용 토큰
	issued    map[string]time.Time // edge → 유효한 인증서의 만료 시각
	validDays float64
	pkiDown   bool
	// ReenrollLimit 은 엣지당 1시간 simplereenroll 허용 횟수다 (C20 과 같게 기본 3, 0 이하면 제한 없음).
	// 넘으면 429 + Retry-After (INTERFACES §5, B14 (9)).
	ReenrollLimit int
	reenrolls     map[string][]time.Time
	codes         map[string]*enrollCode // 등록 코드(정규형) → 토큰 없는 등록 정보
	// Now 는 시험에서 바꿔 끼운다.
	Now func() time.Time
	// IssueAs 가 있으면 발급할 때 CN 을 이 값으로 바꾼다 (잘못된 인증서를 돌려주는 PKI 흉내, 시험용).
	IssueAs string
}

func New(ca *x509.Certificate, caKey crypto.Signer, validDays float64) *Server {
	return &Server{ca: ca, caKey: caKey, validDays: validDays, edges: map[string]string{}, tokens: map[string]*token{}, issued: map[string]time.Time{},
		ReenrollLimit: 3, reenrolls: map[string][]time.Time{}, Now: time.Now}
}

type enrollCode struct {
	Edge      string
	ValidDays float64 // 0 이면 서버 기본값
	Pack      map[string]interface{}
	Expires   time.Time
	Redeems   int
}

// NormalizeCode: 영숫자만, 대문자 (C20 의 EnrollCodes.normalize 와 같다).
func NormalizeCode(c string) string {
	var b strings.Builder
	for _, r := range strings.ToUpper(c) {
		if r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' {
			b.WriteRune(r)
		}
	}
	return b.String()
}

// AddCode 는 등록 코드를 넣는다. pack 은 토큰이 빠진 등록 정보(v, edgeNodeId, groupId, registry, ra, raCaSha256[, hosts])다.
func (s *Server) AddCode(code, edge string, pack map[string]interface{}, ttl time.Duration) {
	if ttl == 0 {
		ttl = 24 * time.Hour
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.codes == nil {
		s.codes = map[string]*enrollCode{}
	}
	s.codes[NormalizeCode(code)] = &enrollCode{Edge: edge, Pack: pack, Expires: time.Now().Add(ttl)}
}

// enrollPack: POST /.well-known/iiot/enroll-pack {"code":"…"} → 등록 정보 + 새 1회용 토큰 (C20 과 같은 계약: 401, 403, 409).
func (s *Server) enrollPack(w http.ResponseWriter, r *http.Request) {
	var in struct {
		Code string `json:"code"`
	}
	b, _ := io.ReadAll(io.LimitReader(r.Body, 4<<10))
	json.Unmarshal(b, &in)
	s.mu.Lock()
	defer s.mu.Unlock()
	c := s.codes[NormalizeCode(in.Code)]
	fail := func(status int, msg string) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(status)
		json.NewEncoder(w).Encode(map[string]interface{}{"status": status, "message": msg})
	}
	switch {
	case r.Method != http.MethodPost:
		fail(405, "POST only")
		return
	case c == nil:
		fail(401, "enroll code unknown")
		return
	case s.Now().After(c.Expires):
		fail(401, "enroll code expired")
		return
	case c.Redeems >= 5:
		fail(401, "enroll code redeem limit 5 reached")
		return
	}
	if _, ok := s.edges[c.Edge]; !ok {
		fail(403, "edge not registered or disabled")
		return
	}
	if exp, ok := s.issued[c.Edge]; ok && exp.After(s.Now()) {
		fail(409, "edge already has a valid certificate")
		return
	}
	c.Redeems++
	tok := fmt.Sprintf("code-%s-%d", NormalizeCode(in.Code), c.Redeems)
	for k, t := range s.tokens { // 그 엣지의 이전 미사용 토큰은 무효
		if t.Edge == c.Edge && !t.Used {
			delete(s.tokens, k)
		}
	}
	vd := c.ValidDays
	if vd <= 0 {
		vd = s.validDays
	}
	s.tokens[tok] = &token{Edge: c.Edge, Expires: c.Expires, ValidDays: vd}
	out := map[string]interface{}{}
	for k, v := range c.Pack {
		out[k] = v
	}
	out["token"] = tok
	out["expiresAt"] = c.Expires.UnixMilli()
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	json.NewEncoder(w).Encode(out)
}

func (s *Server) AddEdge(edge, group string) { s.mu.Lock(); s.edges[edge] = group; s.mu.Unlock() }

// AddToken: ttl<=0 이면 24시간, validDays<=0 이면 서버 기본값.
func (s *Server) AddToken(tok, edge string, ttl time.Duration, validDays float64) {
	if ttl == 0 {
		ttl = 24 * time.Hour
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if validDays <= 0 {
		validDays = s.validDays
	}
	s.tokens[tok] = &token{Edge: edge, Expires: time.Now().Add(ttl), ValidDays: validDays}
}

// Reset 은 그 엣지의 발급 기록을 지운다 (사이트의 edge reissue = 옛 인증서 폐기 흉내).
func (s *Server) Reset(edge string) { s.mu.Lock(); delete(s.issued, edge); s.mu.Unlock() }

func (s *Server) SetPKIDown(d bool) { s.mu.Lock(); s.pkiDown = d; s.mu.Unlock() }
func (s *Server) Counts() (edges, tokens int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.edges), len(s.tokens)
}

// TLSConfig: 클라이언트 인증서는 있으면 검증한다 (simplereenroll 의 mTLS).
func (s *Server) TLSConfig() *tls.Config {
	pool := x509.NewCertPool()
	pool.AddCert(s.ca)
	return &tls.Config{ClientCAs: pool, ClientAuth: tls.VerifyClientCertIfGiven, MinVersion: tls.VersionTLS12}
}

func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/.well-known/est/cacerts", s.cacerts)
	mux.HandleFunc("/.well-known/est/simpleenroll", s.enroll)
	mux.HandleFunc("/.well-known/est/simplereenroll", s.reenroll)
	mux.HandleFunc("/.well-known/iiot/enroll-pack", s.enrollPack)
	mux.HandleFunc("/admin/tokens", s.adminToken)
	mux.HandleFunc("/admin/codes", s.adminCode)
	mux.HandleFunc("/admin/edges", s.adminEdge)
	mux.HandleFunc("/admin/reset", s.adminReset)
	mux.HandleFunc("/admin/pki", s.adminPKI)
	mux.HandleFunc("/admin/state", s.adminState)
	mux.HandleFunc("/admin/ratelimit", s.adminRateLimit)
	mux.HandleFunc("/healthz", func(w http.ResponseWriter, r *http.Request) { fmt.Fprintln(w, "ok") })
	return mux
}

var _ = pem.Decode

func (s *Server) cacerts(w http.ResponseWriter, r *http.Request) {
	b, err := est.EncodeCerts(s.ca)
	if err != nil {
		http.Error(w, err.Error(), 500)
		return
	}
	w.Header().Set("Content-Type", "application/pkcs7-mime; smime-type=certs-only")
	w.Header().Set("Content-Transfer-Encoding", "base64")
	w.Write(b)
}

func readCSR(r *http.Request) (*x509.CertificateRequest, error) {
	body, err := io.ReadAll(io.LimitReader(r.Body, 64<<10))
	if err != nil {
		return nil, err
	}
	txt := strings.TrimSpace(string(body))
	var der []byte
	if strings.HasPrefix(txt, "-----BEGIN") {
		blk, _ := pem.Decode([]byte(txt))
		if blk == nil {
			return nil, fmt.Errorf("bad PEM")
		}
		der = blk.Bytes
	} else if len(body) > 0 && body[0] == 0x30 {
		der = body
	} else {
		der, err = base64.StdEncoding.DecodeString(strings.Join(strings.Fields(txt), ""))
		if err != nil {
			return nil, fmt.Errorf("body is not base64 PKCS#10")
		}
	}
	csr, err := x509.ParseCertificateRequest(der)
	if err != nil {
		return nil, err
	}
	return csr, csr.CheckSignature()
}

func (s *Server) issue(w http.ResponseWriter, csr *x509.CertificateRequest, edge, group string, validDays float64) {
	serial, _ := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 120))
	uri, _ := url.Parse(est.URN(group, edge))
	now := time.Now()
	notAfter := now.Add(time.Duration(validDays * 24 * float64(time.Hour)))
	tpl := &x509.Certificate{SerialNumber: serial,
		Subject:   pkix.Name{CommonName: s.cn(edge), OrganizationalUnit: []string{group}},
		NotBefore: now.Add(-time.Minute), NotAfter: notAfter,
		KeyUsage: x509.KeyUsageDigitalSignature | x509.KeyUsageKeyAgreement, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageClientAuth},
		BasicConstraintsValid: true, URIs: []*url.URL{uri}}
	der, err := x509.CreateCertificate(rand.Reader, tpl, s.ca, csr.PublicKey, s.caKey)
	if err != nil {
		http.Error(w, err.Error(), 500)
		return
	}
	cert, _ := x509.ParseCertificate(der)
	b, _ := est.EncodeCerts(cert)
	s.issued[edge] = notAfter
	log.Printf("issued CN=%s OU=%s notAfter=%s", edge, group, notAfter.Format(time.RFC3339))
	w.Header().Set("Content-Type", "application/pkcs7-mime; smime-type=certs-only")
	w.Header().Set("Content-Transfer-Encoding", "base64")
	w.Write(b)
}

// simpleenroll: 401 토큰 없음·만료·사용됨, 403 ID 불일치, 409 이미 유효한 인증서, 503 PKI 불가.
func (s *Server) enroll(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "POST only", http.StatusMethodNotAllowed)
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	auth := r.Header.Get("Authorization")
	tk := s.tokens[strings.TrimPrefix(auth, "Bearer ")]
	if !strings.HasPrefix(auth, "Bearer ") || tk == nil || tk.Used || time.Now().After(tk.Expires) {
		http.Error(w, "token missing, expired or already used", http.StatusUnauthorized)
		return
	}
	csr, err := readCSR(r)
	if err != nil {
		http.Error(w, "bad CSR: "+err.Error(), http.StatusBadRequest)
		return
	}
	group, ok := s.edges[tk.Edge]
	if !ok || csr.Subject.CommonName != tk.Edge {
		http.Error(w, "CSR id does not match the registered edge", http.StatusForbidden)
		return
	}
	if exp, ok := s.issued[tk.Edge]; ok && time.Now().Before(exp) {
		http.Error(w, "a valid certificate already exists; use simplereenroll", http.StatusConflict)
		return
	}
	if s.pkiDown {
		http.Error(w, "PKI unreachable", http.StatusServiceUnavailable)
		return
	}
	tk.Used = true
	s.issue(w, csr, tk.Edge, group, tk.ValidDays)
}

// simplereenroll: 기존 인증서 mTLS.
func (s *Server) reenroll(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "POST only", http.StatusMethodNotAllowed)
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if r.TLS == nil || len(r.TLS.VerifiedChains) == 0 {
		http.Error(w, "client certificate required", http.StatusUnauthorized)
		return
	}
	cn := r.TLS.VerifiedChains[0][0].Subject.CommonName
	csr, err := readCSR(r)
	if err != nil {
		http.Error(w, "bad CSR: "+err.Error(), http.StatusBadRequest)
		return
	}
	group, ok := s.edges[cn]
	if !ok || csr.Subject.CommonName != cn {
		http.Error(w, "CSR id does not match the client certificate", http.StatusForbidden)
		return
	}
	if s.pkiDown {
		http.Error(w, "PKI unreachable", http.StatusServiceUnavailable)
		return
	}
	// 엣지당 1시간 ReenrollLimit 회 (C20 과 같다)
	now := s.Now()
	var recent []time.Time
	for _, t := range s.reenrolls[cn] {
		if now.Sub(t) < time.Hour {
			recent = append(recent, t)
		}
	}
	if s.ReenrollLimit > 0 && len(recent) >= s.ReenrollLimit {
		retry := int(time.Hour.Seconds() - now.Sub(recent[0]).Seconds())
		if retry < 1 {
			retry = 1
		}
		s.reenrolls[cn] = recent
		w.Header().Set("Retry-After", strconv.Itoa(retry))
		http.Error(w, "simplereenroll rate limit exceeded", http.StatusTooManyRequests)
		return
	}
	s.reenrolls[cn] = append(recent, now)
	s.issue(w, csr, cn, group, s.validDays)
}

// ---- 시험용 관리 API (개발 전용, 인증 없음) ----

// POST /admin/tokens?token=T&edge=E[&ttl=초][&validDays=일]
func (s *Server) adminToken(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	if q.Get("token") == "" || q.Get("edge") == "" {
		http.Error(w, "token and edge required", 400)
		return
	}
	tk := &token{Edge: q.Get("edge"), Expires: time.Now().Add(24 * time.Hour)}
	s.mu.Lock()
	defer s.mu.Unlock()
	tk.ValidDays = s.validDays
	if n, err := strconv.Atoi(q.Get("ttl")); err == nil {
		tk.Expires = time.Now().Add(time.Duration(n) * time.Second)
	}
	if f, err := strconv.ParseFloat(q.Get("validDays"), 64); err == nil {
		tk.ValidDays = f
	}
	s.tokens[q.Get("token")] = tk
	fmt.Fprintln(w, "ok")
}

// POST /admin/codes?code=C&edge=E&registry=H&ra=URL&raCaSha256=HEX[&groupId=G][&ttl=초][&validDays=일][&packEdge=ID][&hosts=이름=IP,…]
// 등록 코드를 넣는다 (사이트 콘솔의 코드 발급 흉내). ttl=0 은 이미 만료된 코드, validDays 는 그 코드로 나가는 인증서의 유효 일수,
// packEdge 는 등록 정보에 적을 엣지 ID 를 토큰의 엣지와 다르게 한다 (ID 불일치 403 시험).
func (s *Server) adminCode(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	for _, k := range []string{"code", "edge", "registry", "ra", "raCaSha256"} {
		if q.Get(k) == "" {
			http.Error(w, "code, edge, registry, ra and raCaSha256 required", 400)
			return
		}
	}
	var ttl time.Duration
	if n, err := strconv.Atoi(q.Get("ttl")); err == nil {
		ttl = time.Duration(n) * time.Second
		if n == 0 {
			ttl = -time.Second
		}
	}
	packEdge := q.Get("edge")
	if v := q.Get("packEdge"); v != "" {
		packEdge = v
	}
	pack := map[string]interface{}{"v": 1, "edgeNodeId": packEdge, "groupId": q.Get("groupId"),
		"registry": q.Get("registry"), "ra": q.Get("ra"), "raCaSha256": q.Get("raCaSha256")}
	if h := q.Get("hosts"); h != "" {
		hosts := map[string]string{}
		for _, kv := range strings.Split(h, ",") {
			if p := strings.SplitN(kv, "=", 2); len(p) == 2 {
				hosts[p[0]] = p[1]
			}
		}
		pack["hosts"] = hosts
	}
	s.AddCode(q.Get("code"), q.Get("edge"), pack, ttl)
	if f, err := strconv.ParseFloat(q.Get("validDays"), 64); err == nil {
		s.mu.Lock()
		s.codes[NormalizeCode(q.Get("code"))].ValidDays = f
		s.mu.Unlock()
	}
	fmt.Fprintln(w, "ok")
}

// POST /admin/edges?edge=E&group=G
func (s *Server) adminEdge(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	if q.Get("edge") == "" || q.Get("group") == "" {
		http.Error(w, "edge and group required", 400)
		return
	}
	s.mu.Lock()
	s.edges[q.Get("edge")] = q.Get("group")
	s.mu.Unlock()
	fmt.Fprintln(w, "ok")
}

// POST /admin/reset?edge=E : 발급 기록을 지운다 (다시 최초 발급 가능)
func (s *Server) adminReset(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	delete(s.issued, r.URL.Query().Get("edge"))
	s.mu.Unlock()
	fmt.Fprintln(w, "ok")
}

// POST /admin/pki?available=false : 503 을 흉내 낸다
func (s *Server) adminPKI(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	s.pkiDown = r.URL.Query().Get("available") == "false"
	s.mu.Unlock()
	fmt.Fprintln(w, "ok")
}

// POST /admin/ratelimit?limit=N[&reset=EDGE] : simplereenroll 1시간 허용 횟수를 바꾸거나 엣지의 기록을 지운다
func (s *Server) adminRateLimit(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	s.mu.Lock()
	if n, err := strconv.Atoi(q.Get("limit")); err == nil {
		s.ReenrollLimit = n
	}
	if e := q.Get("reset"); e != "" {
		delete(s.reenrolls, e)
	}
	s.mu.Unlock()
	fmt.Fprintln(w, "ok")
}

func (s *Server) adminState(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	defer s.mu.Unlock()
	// 토큰 값은 내보내지 않는다
	used := 0
	for _, t := range s.tokens {
		if t.Used {
			used++
		}
	}
	json.NewEncoder(w).Encode(map[string]interface{}{"edges": s.edges, "issued": s.issued, "tokens": len(s.tokens), "tokensUsed": used, "pkiDown": s.pkiDown,
		"reenrollLimit": s.ReenrollLimit})
}

func (s *Server) cn(edge string) string {
	if s.IssueAs != "" {
		return s.IssueAs
	}
	return edge
}

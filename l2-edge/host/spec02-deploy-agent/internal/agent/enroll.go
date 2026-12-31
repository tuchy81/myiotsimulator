package agent

import (
	"context"
	"crypto/x509"
	"encoding/pem"
	"errors"
	"fmt"
	"net/http"
	"os"
	"regexp"
	"strings"
	"time"

	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/est"
	"github.com/myiot/iiot-agent/internal/keys"
	"github.com/myiot/iiot-agent/internal/state"
)

var nodeIDRe = regexp.MustCompile(`^[A-Z0-9-]{1,32}$`)

type EnrollOpts struct {
	Edge, Token, Registry, RA string
	// TokenSource 는 Token 이 비어 있을 때만, 실제로 토큰이 필요해진 시점에 부른다 (표준 입력).
	TokenSource       func() (string, error)
	PlainHTTP         bool // --dev 전용
	Intervals         config.Intervals
	HealthGateSeconds int
	KeepReleases      int
	SkipSync          bool
}

func certPEM(c *x509.Certificate) []byte {
	return pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: c.Raw})
}

func (a *Agent) estClient(ra string) (*est.Client, error) {
	roots, err := a.roots()
	if err != nil {
		return nil, err
	}
	if !strings.HasPrefix(ra, "https://") {
		return nil, fmt.Errorf("ra must be an https:// URL")
	}
	return &est.Client{Base: ra, Roots: roots}, nil
}

// estExit 는 EST 오류를 종료 코드로 바꾼다 (스펙 00 §7).
func estExit(err error) *ExitError {
	var e *est.Error
	if errors.As(err, &e) {
		switch e.Status {
		case http.StatusUnauthorized:
			return exitErr(ExitToken, "등록 토큰이 없거나 만료됐거나 이미 쓰였다 (HTTP 401). 새 토큰을 받아 다시 실행한다")
		case http.StatusForbidden:
			return exitErr(ExitIDMismatch, "엣지 ID 가 등록값과 다르다 (HTTP 403)")
		case http.StatusTooManyRequests:
			msg := "인증서 갱신 횟수 제한 (HTTP 429, 엣지당 1시간 3회). 기존 인증서를 유지한다"
			if e.RetryAfter > 0 {
				msg += fmt.Sprintf(". %d초 뒤 다시 시도한다", e.RetryAfter)
			}
			return exitErr(ExitRateLimit, "%s", msg)
		case http.StatusServiceUnavailable:
			return exitErr(ExitPKI, "PKI 에 닿지 않는다 (HTTP 503). 5분 뒤 다시 시도한다: %s", e.Reason)
		}
		return exitErr(ExitPKI, "EST 오류: HTTP %d", e.Status)
	}
	return exitErr(ExitPKI, "EST 오류: %v", err)
}

// Enroll 은 스펙 02 §6.1 이다. already=true 면 이미 등록된 엣지라 아무것도 바꾸지 않았다.
// 토큰은 메모리에서만 쓰고 디스크와 로그에 남기지 않는다.
func (a *Agent) Enroll(ctx context.Context, o EnrollOpts) (already bool, err error) {
	if !nodeIDRe.MatchString(o.Edge) {
		return false, exitErr(ExitIDMismatch, "엣지 ID 형식이 맞지 않는다 (^[A-Z0-9-]{1,32}$)")
	}
	// 다시 실행해도 안전: 이미 등록됐으면 상태만 보여준다 (MUST)
	if cfg, cerr := config.Load(a.P.AgentYAML()); cerr == nil {
		if cert, err := a.LoadCert(); err == nil {
			if cfg.EdgeNodeID != o.Edge || cert.Subject.CommonName != o.Edge {
				return true, exitErr(ExitIDMismatch, "이 PC 는 이미 %s 로 등록돼 있다", cfg.EdgeNodeID)
			}
			return true, nil
		}
	}
	if o.Registry == "" || o.RA == "" {
		return false, exitErr(ExitPKI, "--registry 와 --ra 가 필요하다")
	}
	if o.PlainHTTP && !a.Dev {
		return false, exitErr(ExitPKI, "--plain-http 는 --dev 에서만 쓸 수 있다")
	}
	// 1–2. 키 공급자 (운영: TPM, 개발: PEM 파일)
	prov, err := keys.Open(a.P, a.Dev)
	if err != nil {
		return false, exitErr(ExitPKI, "%v", err)
	}
	cl, err := a.estClient(o.RA)
	if err != nil {
		return false, exitErr(ExitPKI, "%v", err)
	}
	roots, _ := a.roots()

	var cert *x509.Certificate
	existing, _ := a.LoadCert()
	if existing != nil && existing.Subject.CommonName == o.Edge && existing.NotAfter.After(a.Now()) {
		// 인증서는 받았는데 agent.yaml 을 쓰기 전에 끊긴 경우: 6단계부터 잇는다
		cert = existing
	} else {
		if strings.TrimSpace(o.Token) == "" && o.TokenSource != nil {
			t, err := o.TokenSource()
			if err != nil {
				return false, exitErr(ExitToken, "토큰을 읽지 못했다: %v", err)
			}
			o.Token = t
		}
		if strings.TrimSpace(o.Token) == "" {
			return false, exitErr(ExitToken, "등록 토큰이 없다 (--token 또는 표준 입력)")
		}
		// 3. CA 체인을 받아 골든 이미지의 루트로 검증
		cas, err := cl.CACerts(ctx)
		if err != nil {
			return false, estExit(err)
		}
		chain, err := verifyCAs(cas, roots, a.Now())
		if err != nil {
			return false, exitErr(ExitPKI, "CA 체인 검증 실패: %v", err)
		}
		key, err := prov.Load()
		if errors.Is(err, os.ErrNotExist) {
			key, err = prov.Generate()
		}
		if err != nil {
			return false, exitErr(ExitPKI, "키 생성 실패: %v", err)
		}
		// 4. CSR → simpleenroll
		csr, err := est.NewCSR(key, o.Edge, "")
		if err != nil {
			return false, exitErr(ExitPKI, "CSR: %v", err)
		}
		cert, err = cl.SimpleEnroll(ctx, csr, key.Public(), strings.TrimSpace(o.Token))
		var ee *est.Error
		if errors.As(err, &ee) && ee.Status == http.StatusConflict {
			// 409: 이미 유효한 인증서가 있다 → 갱신 경로로 전환 (스펙 00 §7)
			if existing == nil || existing.Subject.CommonName != o.Edge {
				return false, exitErr(ExitPKI, "RA 에 이미 유효한 인증서가 있는데 (HTTP 409) 이 PC 에는 없다. RA 에서 폐기한 뒤 다시 등록한다")
			}
			a.logf("HTTP 409: 갱신 경로로 전환한다")
			cert, err = cl.SimpleReenroll(ctx, csr, existing, key)
		}
		if err != nil {
			return false, estExit(err)
		}
		// 5. CN·SAN 확인 뒤 저장
		if _, err := est.CheckIdentity(cert, o.Edge); err != nil {
			return false, exitErr(ExitIDMismatch, "%v", err)
		}
		if err := verifyLeaf(cert, roots, cas, a.Now()); err != nil {
			return false, exitErr(ExitPKI, "발급된 인증서 검증 실패: %v", err)
		}
		if err := config.WriteFileAtomic(a.P.CACrt(), chain, 0o644); err != nil {
			return false, exitErr(ExitPKI, "%v", err)
		}
		if err := config.WriteFileAtomic(a.P.KeyRef(), []byte(prov.Ref()+"\n"), 0o644); err != nil {
			return false, exitErr(ExitPKI, "%v", err)
		}
		if err := config.WriteFileAtomic(a.P.EdgeCrt(), certPEM(cert), 0o644); err != nil {
			return false, exitErr(ExitPKI, "%v", err)
		}
		a.logf("인증서 발급 완료: CN=%s, 만료 %s", cert.Subject.CommonName, cert.NotAfter.Format(time.RFC3339))
	}

	// 6. agent.yaml, 상태, 첫 동기화
	cfg := config.Defaults()
	cfg.EdgeNodeID, cfg.Registry, cfg.RA = o.Edge, o.Registry, o.RA
	cfg.Dev, cfg.RegistryPlainHTTP = a.Dev, o.PlainHTTP
	if o.Intervals.Sync > 0 {
		cfg.Intervals.Sync = o.Intervals.Sync
	}
	if o.Intervals.Health > 0 {
		cfg.Intervals.Health = o.Intervals.Health
	}
	if o.Intervals.CertCheck > 0 {
		cfg.Intervals.CertCheck = o.Intervals.CertCheck
	}
	if o.HealthGateSeconds > 0 {
		cfg.HealthGateSeconds = o.HealthGateSeconds
	}
	if o.KeepReleases > 0 {
		cfg.KeepReleases = o.KeepReleases
	}
	if err := config.Save(a.P.AgentYAML(), &cfg); err != nil {
		return false, exitErr(ExitPKI, "agent.yaml: %v", err)
	}
	unlock, err := a.lock(true)
	if err != nil {
		return false, err
	}
	st, _ := a.loadState()
	if st == nil {
		st = &state.State{State: state.Unenrolled}
	}
	if st.State == state.Unenrolled {
		st.To(state.Enrolled)
	}
	a.saveState(st)
	unlock()
	if o.SkipSync {
		return false, nil
	}
	if err := a.Sync(ctx); err != nil {
		return false, exitErr(ExitBundle, "등록은 끝났으나 첫 동기화에 실패했다: %v", err)
	}
	return false, nil
}

// verifyCAs 는 /cacerts 응답의 인증서가 모두 골든 이미지 루트로 이어지는지 본다. PEM 체인을 돌려준다.
func verifyCAs(cas []*x509.Certificate, roots *x509.CertPool, now time.Time) ([]byte, error) {
	inter := x509.NewCertPool()
	for _, c := range cas {
		inter.AddCert(c)
	}
	var out []byte
	for _, c := range cas {
		if !c.IsCA {
			return nil, fmt.Errorf("cacerts 에 CA 가 아닌 인증서가 있다")
		}
		if _, err := c.Verify(x509.VerifyOptions{Roots: roots, Intermediates: inter, CurrentTime: now, KeyUsages: []x509.ExtKeyUsage{x509.ExtKeyUsageAny}}); err != nil {
			return nil, err
		}
		out = append(out, certPEM(c)...)
	}
	return out, nil
}

func verifyLeaf(cert *x509.Certificate, roots *x509.CertPool, cas []*x509.Certificate, now time.Time) error {
	inter := x509.NewCertPool()
	for _, c := range cas {
		inter.AddCert(c)
	}
	_, err := cert.Verify(x509.VerifyOptions{Roots: roots, Intermediates: inter, CurrentTime: now, KeyUsages: []x509.ExtKeyUsage{x509.ExtKeyUsageClientAuth}})
	return err
}

// RenewThresholdDays: 잔여 30일 이하이면 갱신한다 (스펙 02 §6.6, renew --if-due).
const RenewThresholdDays = 30

// RenewOpts 는 갱신 선택이다 (B14 (9)).
type RenewOpts struct {
	IfDue   bool   // 잔여 30일 이하일 때만 (데몬의 자동 확인)
	Rekey   bool   // 새 키를 만들어 갱신
	Trigger string // auto | manual
}

// Renew 는 예전 호출 형태다. force=false 면 --if-due 와 같다.
func (a *Agent) Renew(ctx context.Context, force bool) (renewed bool, err error) {
	trig := "manual"
	if !force {
		trig = "auto"
	}
	return a.RenewWith(ctx, RenewOpts{IfDue: !force, Trigger: trig})
}

// RenewWith 는 인증서를 갱신한다. IfDue 가 아니면 잔여일과 무관하게 지금 한다 (X13, I-16 정리).
// 현재 인증서의 mTLS 로 simplereenroll → 검증 → 파일 교체 → uplink 재시작. 실패하면 기존 인증서·키를 그대로 둔다.
// 429 (C20 의 엣지당 1시간 3회 제한) 는 종료 24.
func (a *Agent) RenewWith(ctx context.Context, o RenewOpts) (renewed bool, err error) {
	cfg, err := a.loadConfig()
	if err != nil {
		return false, exitErr(ExitPKI, "등록되지 않았다: %v", err)
	}
	cert, err := a.LoadCert()
	if err != nil {
		return false, exitErr(ExitPKI, "엣지 인증서가 없다")
	}
	unlock, err := a.lock(true)
	if err != nil {
		return false, err
	}
	defer unlock()
	st, err := a.loadState()
	if err != nil {
		return false, exitErr(ExitPKI, "%v", err)
	}
	defer a.saveState(st)
	st.LastCertCheckTs = a.Now().UnixMilli()
	if o.IfDue && a.certDaysLeft(cert) > RenewThresholdDays {
		return false, nil
	}
	if o.Trigger == "" {
		o.Trigger = "manual"
	}
	var restoreKey func()
	fail := func(e *ExitError) (bool, error) {
		if restoreKey != nil {
			restoreKey()
		}
		st.CertRenewFailures++
		r := state.RenewRecord{Ts: a.Now().UnixMilli(), Trigger: o.Trigger, Result: "failed", Message: e.Error()}
		if e.Code == ExitRateLimit {
			r.Result = "rate_limited"
		}
		st.AddRenew(r)
		a.logf("인증서 갱신 실패 (%d회째): %v", st.CertRenewFailures, e)
		return false, e
	}
	prov, err := keys.Open(a.P, a.Dev)
	if err != nil {
		return fail(exitErr(ExitPKI, "%v", err))
	}
	key, err := prov.Load()
	if err != nil {
		return fail(exitErr(ExitPKI, "엣지 키를 열 수 없다"))
	}
	cl, err := a.estClient(cfg.RA)
	if err != nil {
		return fail(exitErr(ExitPKI, "%v", err))
	}
	newKey := key
	if o.Rekey {
		// 새 키. 실패하면 이전 키로 되돌린다 (개발 PEM 파일 키. TPM 은 새 핸들을 만들고 이전 핸들을 둔다)
		prev, rerr := os.ReadFile(a.P.EdgeKey())
		newKey, err = prov.Generate()
		if err != nil {
			return fail(exitErr(ExitPKI, "새 키 생성 실패: %v", err))
		}
		if rerr == nil {
			restoreKey = func() { config.WriteFileAtomic(a.P.EdgeKey(), prev, 0o644) }
		}
	}
	group, _ := est.CheckIdentity(cert, cfg.EdgeNodeID)
	csr, err := est.NewCSR(newKey, cfg.EdgeNodeID, group)
	if err != nil {
		return fail(exitErr(ExitPKI, "CSR: %v", err))
	}
	newCert, err := cl.SimpleReenrollKey(ctx, csr, cert, key, newKey.Public())
	if err != nil {
		return fail(estExit(err))
	}
	if _, err := est.CheckIdentity(newCert, cfg.EdgeNodeID); err != nil {
		return fail(exitErr(ExitPKI, "%v", err))
	}
	roots, _ := a.roots()
	cas := a.loadCAChain()
	if err := verifyLeaf(newCert, roots, cas, a.Now()); err != nil {
		return fail(exitErr(ExitPKI, "갱신된 인증서 검증 실패: %v", err))
	}
	if err := config.WriteFileAtomic(a.P.EdgeCrt(), certPEM(newCert), 0o644); err != nil {
		return fail(exitErr(ExitPKI, "%v", err))
	}
	restoreKey = nil
	st.CertRenewFailures = 0
	st.AddRenew(state.RenewRecord{Ts: a.Now().UnixMilli(), Trigger: o.Trigger, Result: "ok", Serial: SerialHex(newCert),
		NotAfter: newCert.NotAfter.UTC().Format(time.RFC3339)})
	a.logf("인증서 갱신 완료: 만료 %s", newCert.NotAfter.Format(time.RFC3339))
	a.restartService(ctx, UplinkService)
	return true, nil
}

// restartService 는 그 서비스 컨테이너를 재시작한다. 인증서 갱신 뒤 uplink: 그동안의 메시지는 로컬 버스 큐와 저널이 지킨다 (스펙 02 §6.6).
func (a *Agent) restartService(ctx context.Context, svc string) bool {
	cs, err := a.Docker.Containers(ctx)
	if err != nil {
		return false
	}
	done := false
	for _, c := range cs {
		if c.Service == svc {
			if err := a.Docker.Restart(ctx, c.ID); err != nil {
				a.logf("%s 재시작 실패: %v", svc, err)
			} else {
				a.logf("%s 재시작", svc)
				done = true
			}
		}
	}
	return done
}

func (a *Agent) loadCAChain() []*x509.Certificate {
	var cas []*x509.Certificate
	if b, err := os.ReadFile(a.P.CACrt()); err == nil {
		for {
			var blk *pem.Block
			blk, b = pem.Decode(b)
			if blk == nil {
				break
			}
			if c, err := x509.ParseCertificate(blk.Bytes); err == nil {
				cas = append(cas, c)
			}
		}
	}
	return cas
}

// SerialHex 는 인증서 일련번호를 "4A:1F:…" 로 쓴다.
func SerialHex(c *x509.Certificate) string {
	b := c.SerialNumber.Bytes()
	parts := make([]string, len(b))
	for i, x := range b {
		parts[i] = fmt.Sprintf("%02X", x)
	}
	return strings.Join(parts, ":")
}

// IsPKIUnavailable 은 503 (5분 뒤 재시도 대상) 인지 본다.
func IsPKIUnavailable(err error) bool {
	return err != nil && strings.Contains(err.Error(), "HTTP 503")
}

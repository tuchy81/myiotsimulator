package agent

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/myiot/iiot-agent/internal/config"
)

// ---- 등록 코드 (짧은 임시 번호) ----
//
// 사이트 콘솔이 엣지마다 8자 코드("K7QF-2M9P")를 발급한다. 엣지에서는 사이트 주소와 그 코드만 넣는다:
// 에이전트가 등록 프록시(C20)에 코드를 내고 등록 꾸러미(주소·RA CA 지문·hosts·1회용 토큰)를 받아
// enroll --pack 과 같은 길로 등록한다. 꾸러미는 메모리에서만 쓴다.

// EnrollPackPath 는 C20 의 코드 교환 경로다 (POST, 본문 {"code":"…"}).
const EnrollPackPath = "/.well-known/iiot/enroll-pack"

// DefaultSitePort 는 사이트 주소에 포트가 없을 때 쓰는 등록 프록시 포트다.
const DefaultSitePort = "8443"

// EnrolledAs 는 이 PC 가 이미 등록돼 있으면 그 엣지 ID 를 돌려준다. 아니면 "".
func (a *Agent) EnrolledAs() string {
	cfg, err := config.Load(a.P.AgentYAML())
	if err != nil {
		return ""
	}
	if _, err := a.LoadCert(); err != nil {
		return ""
	}
	return cfg.EdgeNodeID
}

// SiteHint 는 골든 이미지나 설치 담당자가 적어 둔 사이트 주소(/etc/iiot/site, 한 줄)다. 없으면 "".
// 있으면 엣지에서는 등록 코드만 넣으면 된다.
func (a *Agent) SiteHint() string {
	b, err := os.ReadFile(a.P.SiteFile())
	if err != nil {
		return ""
	}
	for _, l := range strings.Split(string(b), "\n") {
		if l = strings.TrimSpace(l); l != "" && !strings.HasPrefix(l, "#") {
			return l
		}
	}
	return ""
}

// NormalizeSite 는 사람이 친 사이트 주소를 https://host:port 로 만든다.
// "10.30.1.10", "est.p03.local", "est.p03.local:8443", "https://est.p03.local:8443" 을 모두 받는다.
func NormalizeSite(site string) (string, error) {
	s := strings.TrimSpace(site)
	if s == "" {
		return "", fmt.Errorf("사이트 주소가 없다")
	}
	if strings.HasPrefix(s, "http://") {
		return "", fmt.Errorf("사이트 주소는 https 여야 한다")
	}
	if !strings.Contains(s, "://") {
		s = "https://" + s
	}
	u, err := url.Parse(s)
	if err != nil || u.Scheme != "https" || u.Hostname() == "" {
		return "", fmt.Errorf("사이트 주소 %q 를 읽지 못했다 (예: 10.30.1.10 또는 est.p03.local)", site)
	}
	port := u.Port()
	if port == "" {
		port = DefaultSitePort
	}
	return "https://" + net.JoinHostPort(u.Hostname(), port), nil
}

// FetchPack 은 등록 코드를 사이트의 등록 프록시에 내고 등록 꾸러미를 받는다.
//
// 이 시점에는 이름 풀이(hosts)가 아직 없어 IP 로 붙는 일이 많다. 그래서 서버 인증서는 이름 대신
// ① 골든 이미지의 신뢰 앵커(ca-roots.pem)로 이어지는 서버 인증서인지 TLS 연결 때 보고(아니면 코드를 보내지 않는다),
// ② 받은 꾸러미의 RA 이름이 그 인증서의 이름과 맞는지 본다. 그 뒤 실제 등록은 RA 이름으로 다시 붙어 평소대로 검증한다.
// 종료 코드: 10 코드 오류(틀림·만료·사용됨), 12 사이트 불가·인증서 문제·이미 유효한 인증서, 24 오답 횟수 제한.
func (a *Agent) FetchPack(ctx context.Context, site, code string) (*EnrollPack, error) {
	base, err := NormalizeSite(site)
	if err != nil {
		return nil, exitErr(ExitPKI, "%v", err)
	}
	if strings.TrimSpace(code) == "" {
		return nil, exitErr(ExitToken, "등록 코드가 없다")
	}
	roots, err := a.roots()
	if err != nil {
		return nil, exitErr(ExitPreflight, "%v", err)
	}
	var leaf *x509.Certificate
	tc := &tls.Config{MinVersion: tls.VersionTLS12, InsecureSkipVerify: true, // 이름은 아래에서 꾸러미의 RA 이름으로 본다. 체인은 여기서 본다
		VerifyConnection: func(cs tls.ConnectionState) error {
			if len(cs.PeerCertificates) == 0 {
				return errors.New("서버 인증서가 없다")
			}
			inter := x509.NewCertPool()
			for _, c := range cs.PeerCertificates[1:] {
				inter.AddCert(c)
			}
			if _, err := cs.PeerCertificates[0].Verify(x509.VerifyOptions{Roots: roots, Intermediates: inter, CurrentTime: a.Now(),
				KeyUsages: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}); err != nil {
				return err
			}
			leaf = cs.PeerCertificates[0]
			return nil
		}}
	body, _ := json.Marshal(map[string]string{"code": strings.TrimSpace(code)})
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, base+EnrollPackPath, bytes.NewReader(body))
	if err != nil {
		return nil, exitErr(ExitPKI, "%v", err)
	}
	req.Header.Set("Content-Type", "application/json")
	hc := &http.Client{Timeout: 20 * time.Second, Transport: &http.Transport{TLSClientConfig: tc, Proxy: nil}}
	resp, err := hc.Do(req)
	if err != nil {
		var ue *url.Error
		if errors.As(err, &ue) {
			err = ue.Err
		}
		var ce x509.CertificateInvalidError
		var ua x509.UnknownAuthorityError
		switch {
		case errors.As(err, &ce) && ce.Reason == x509.Expired:
			return nil, exitErr(ExitPKI, "사이트 %s 의 인증서가 유효기간 밖이다. 이 PC 의 시계(%s)를 먼저 확인한다: %v", base, a.Now().Format("2006-01-02 15:04"), err)
		case errors.As(err, &ua), errors.As(err, &ce):
			return nil, exitErr(ExitPKI, "사이트 %s 의 인증서가 이 PC 의 신뢰 앵커(ca-roots.pem)로 검증되지 않는다. 주소가 맞는지 확인한다. 코드는 보내지 않았다: %v", base, err)
		}
		return nil, exitErr(ExitPKI, "사이트 %s 에 닿지 않는다. 주소와 상위망 연결을 확인한다: %v", base, err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
	switch resp.StatusCode {
	case http.StatusOK:
	case http.StatusUnauthorized:
		return nil, exitErr(ExitToken, "등록 코드가 틀렸거나 만료됐거나 이미 쓰였다 (HTTP 401). 사이트 콘솔에서 코드를 다시 발급받는다")
	case http.StatusForbidden:
		return nil, exitErr(ExitToken, "이 코드의 엣지가 사이트에 등록돼 있지 않거나 비활성이다 (HTTP 403)")
	case http.StatusConflict:
		return nil, exitErr(ExitPKI, "이 엣지에는 이미 유효한 인증서가 있다 (HTTP 409). PC 를 바꾼 것이면 사이트 콘솔에서 '재발급'을 한 뒤 코드를 다시 받는다")
	case http.StatusTooManyRequests:
		msg := "틀린 코드를 여러 번 넣어 잠시 막혔다 (HTTP 429)"
		if n, _ := strconv.Atoi(strings.TrimSpace(resp.Header.Get("Retry-After"))); n > 0 {
			msg += fmt.Sprintf(". %d초 뒤 다시 시도한다", n)
		}
		return nil, exitErr(ExitRateLimit, "%s", msg)
	case http.StatusNotFound:
		return nil, exitErr(ExitPKI, "사이트 %s 가 등록 코드를 받지 않는다 (HTTP 404). 사이트 스택이 예전 버전이면 등록 꾸러미(enroll --pack)를 쓴다", base)
	default:
		return nil, exitErr(ExitPKI, "사이트 %s 가 코드를 처리하지 못했다 (HTTP %d). 잠시 뒤 다시 시도한다", base, resp.StatusCode)
	}
	var p EnrollPack
	if err := json.Unmarshal(bytes.TrimSpace(b), &p); err != nil {
		return nil, exitErr(ExitPKI, "사이트의 응답이 등록 꾸러미가 아니다")
	}
	if err := p.Validate(a.Now()); err != nil {
		return nil, err
	}
	if leaf == nil {
		return nil, exitErr(ExitPKI, "서버 인증서를 확인하지 못했다")
	}
	if err := leaf.VerifyHostname(hostOf(p.RA)); err != nil {
		return nil, exitErr(ExitPKI, "코드를 받은 서버(%s)의 인증서가 꾸러미의 RA 이름 %s 와 맞지 않는다. 등록을 중단한다", base, hostOf(p.RA))
	}
	return &p, nil
}

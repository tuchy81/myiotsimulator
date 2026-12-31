// Package est 는 IF-5 인증서 등록 (스펙 00 §7, RFC 7030) 클라이언트다.
package est

import (
	"bytes"
	"context"
	"crypto"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/pem"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/smallstep/pkcs7"
)

const wellKnown = "/.well-known/est/"

// Error 는 EST 서버가 돌려준 HTTP 오류다. 본문은 로그에 쓰지 않는다 (짧은 사유만).
type Error struct {
	Status int
	Reason string
	// RetryAfter 는 429·503 응답의 Retry-After 값(초)이다. 없으면 0 (B14 (9)).
	RetryAfter int
}

func (e *Error) Error() string { return fmt.Sprintf("EST HTTP %d %s", e.Status, e.Reason) }

type Client struct {
	Base  string // https://est.p03.local:8443
	Roots *x509.CertPool
	// 시험용
	Timeout time.Duration
}

func (c *Client) httpClient(clientCert *tls.Certificate) *http.Client {
	tc := &tls.Config{RootCAs: c.Roots, MinVersion: tls.VersionTLS12}
	if clientCert != nil {
		tc.Certificates = []tls.Certificate{*clientCert}
	}
	t := c.Timeout
	if t == 0 {
		t = 30 * time.Second
	}
	return &http.Client{Timeout: t, Transport: &http.Transport{TLSClientConfig: tc}}
}

func (c *Client) url(op string) string { return strings.TrimRight(c.Base, "/") + wellKnown + op }

func (c *Client) do(ctx context.Context, hc *http.Client, method, op string, hdr map[string]string, body []byte) ([]byte, error) {
	var rd io.Reader
	if body != nil {
		rd = bytes.NewReader(body)
	}
	req, err := http.NewRequestWithContext(ctx, method, c.url(op), rd)
	if err != nil {
		return nil, err
	}
	for k, v := range hdr {
		req.Header.Set(k, v)
	}
	resp, err := hc.Do(req)
	if err != nil {
		// url.Error 는 주소만 담는다. 토큰은 헤더에 있어 여기 섞이지 않는다.
		if ue, ok := err.(*url.Error); ok {
			err = ue.Err
		}
		return nil, &Error{Status: http.StatusServiceUnavailable, Reason: "RA unreachable: " + err.Error()}
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != http.StatusOK {
		reason := strings.TrimSpace(string(b))
		if len(reason) > 200 {
			reason = reason[:200]
		}
		ra, _ := strconv.Atoi(strings.TrimSpace(resp.Header.Get("Retry-After")))
		return nil, &Error{Status: resp.StatusCode, Reason: reason, RetryAfter: ra}
	}
	return b, nil
}

// DecodeCerts 는 PKCS#7 certs-only 응답을 읽는다. RFC 7030 의 base64 본문, 원시 DER, PEM 을 모두 받는다.
func DecodeCerts(body []byte) ([]*x509.Certificate, error) {
	trim := bytes.TrimSpace(body)
	var der []byte
	if bytes.HasPrefix(trim, []byte("-----BEGIN")) {
		var certs []*x509.Certificate
		rest := trim
		for {
			var blk *pem.Block
			blk, rest = pem.Decode(rest)
			if blk == nil {
				break
			}
			if blk.Type == "CERTIFICATE" {
				c, err := x509.ParseCertificate(blk.Bytes)
				if err != nil {
					return nil, err
				}
				certs = append(certs, c)
			} else {
				der = blk.Bytes
			}
		}
		if len(certs) > 0 {
			return certs, nil
		}
	} else if len(trim) > 0 && trim[0] == 0x30 {
		der = trim
	} else {
		clean := strings.Map(func(r rune) rune {
			if r == '\n' || r == '\r' || r == ' ' || r == '\t' {
				return -1
			}
			return r
		}, string(trim))
		d, err := base64.StdEncoding.DecodeString(clean)
		if err != nil {
			return nil, fmt.Errorf("EST response is not base64 PKCS#7")
		}
		der = d
	}
	if len(der) == 0 {
		return nil, fmt.Errorf("empty EST response")
	}
	p7, err := pkcs7.Parse(der)
	if err != nil {
		return nil, fmt.Errorf("PKCS#7: %w", err)
	}
	if len(p7.Certificates) == 0 {
		return nil, fmt.Errorf("PKCS#7 has no certificates")
	}
	return p7.Certificates, nil
}

// EncodeCerts 는 certs-only PKCS#7 을 base64 로 만든다 (모의 서버와 시험용).
func EncodeCerts(certs ...*x509.Certificate) ([]byte, error) {
	var raw []byte
	for _, c := range certs {
		raw = append(raw, c.Raw...)
	}
	der, err := pkcs7.DegenerateCertificate(raw)
	if err != nil {
		return nil, err
	}
	return []byte(base64.StdEncoding.EncodeToString(der)), nil
}

// CACerts 는 CA 체인을 받는다. 호출자가 골든 이미지의 루트로 검증한다.
func (c *Client) CACerts(ctx context.Context) ([]*x509.Certificate, error) {
	b, err := c.do(ctx, c.httpClient(nil), http.MethodGet, "cacerts", nil, nil)
	if err != nil {
		return nil, err
	}
	return DecodeCerts(b)
}

func csrHeaders() map[string]string {
	return map[string]string{"Content-Type": "application/pkcs10", "Content-Transfer-Encoding": "base64", "Accept": "application/pkcs7-mime"}
}

func leaf(certs []*x509.Certificate, pub crypto.PublicKey) (*x509.Certificate, error) {
	type eq interface{ Equal(crypto.PublicKey) bool }
	for _, c := range certs {
		if k, ok := c.PublicKey.(eq); ok && k.Equal(pub) {
			return c, nil
		}
	}
	return nil, fmt.Errorf("EST response has no certificate for our key")
}

// SimpleEnroll 은 1회용 토큰으로 최초 발급을 요청한다. 토큰은 헤더로만 보내고 어디에도 저장하지 않는다.
func (c *Client) SimpleEnroll(ctx context.Context, csrDER []byte, pub crypto.PublicKey, token string) (*x509.Certificate, error) {
	h := csrHeaders()
	h["Authorization"] = "Bearer " + token
	b, err := c.do(ctx, c.httpClient(nil), http.MethodPost, "simpleenroll", h, []byte(base64.StdEncoding.EncodeToString(csrDER)))
	if err != nil {
		return nil, err
	}
	certs, err := DecodeCerts(b)
	if err != nil {
		return nil, err
	}
	return leaf(certs, pub)
}

// SimpleReenroll 은 현재 인증서의 mTLS 로 갱신을 요청한다.
func (c *Client) SimpleReenroll(ctx context.Context, csrDER []byte, current *x509.Certificate, key crypto.Signer) (*x509.Certificate, error) {
	return c.SimpleReenrollKey(ctx, csrDER, current, key, key.Public())
}

// SimpleReenrollKey 는 현재 키(tlsKey)의 mTLS 로 새 키(newPub)의 CSR 을 보낸다 (renew --rekey).
func (c *Client) SimpleReenrollKey(ctx context.Context, csrDER []byte, current *x509.Certificate, tlsKey crypto.Signer, newPub crypto.PublicKey) (*x509.Certificate, error) {
	key := tlsKey
	tc := &tls.Certificate{Certificate: [][]byte{current.Raw}, PrivateKey: key, Leaf: current}
	b, err := c.do(ctx, c.httpClient(tc), http.MethodPost, "simplereenroll", csrHeaders(), []byte(base64.StdEncoding.EncodeToString(csrDER)))
	if err != nil {
		return nil, err
	}
	certs, err := DecodeCerts(b)
	if err != nil {
		return nil, err
	}
	return leaf(certs, newPub)
}

// URN 은 SAN URI 값이다 (스펙 00 §7).
func URN(group, edge string) string { return "urn:iiot:" + group + ":" + edge }

// NewCSR 은 Subject CN={edge} 의 PKCS#10 을 만든다. group 을 알면 OU 와 SAN URI 도 요청한다.
// (최초 등록 때는 사람이 넣는 값이 4개뿐이라 group 을 모른다. PKI 가 등록값으로 OU·SAN 을 기입한다.)
func NewCSR(key crypto.Signer, edge, group string) ([]byte, error) {
	t := &x509.CertificateRequest{Subject: pkix.Name{CommonName: edge}}
	if group != "" {
		t.Subject.OrganizationalUnit = []string{group}
		u, err := url.Parse(URN(group, edge))
		if err != nil {
			return nil, err
		}
		t.URIs = []*url.URL{u}
	}
	return x509.CreateCertificateRequest(rand.Reader, t, key)
}

// CheckIdentity 는 받은 인증서의 CN 과 SAN URI 가 요청한 엣지 ID 와 같은지 본다 (스펙 02 §6.1-5). group 을 돌려준다.
func CheckIdentity(cert *x509.Certificate, edge string) (string, error) {
	if cert.Subject.CommonName != edge {
		return "", fmt.Errorf("certificate CN %q does not match edge id %q", cert.Subject.CommonName, edge)
	}
	for _, u := range cert.URIs {
		parts := strings.Split(u.String(), ":")
		if len(parts) == 4 && parts[0] == "urn" && parts[1] == "iiot" && parts[3] == edge {
			if len(cert.Subject.OrganizationalUnit) > 0 && cert.Subject.OrganizationalUnit[0] != parts[2] {
				return "", fmt.Errorf("certificate OU does not match SAN group")
			}
			return parts[2], nil
		}
	}
	return "", fmt.Errorf("certificate SAN URI does not match edge id %q", edge)
}

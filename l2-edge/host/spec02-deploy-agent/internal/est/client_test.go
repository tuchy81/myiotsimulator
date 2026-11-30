package est_test

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"errors"
	"io"
	"log"
	"math/big"
	"net"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/myiot/iiot-agent/internal/est"
	"github.com/myiot/iiot-agent/internal/estmock"
)

// EST 클라이언트를 httptest (TLS) 위의 모의 서버로 시험한다: cacerts, simpleenroll, simplereenroll(mTLS), 401/403/409/503.
func TestClientAgainstMock(t *testing.T) {
	caKey, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	caTpl := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "test CA"}, NotBefore: time.Now().Add(-time.Hour),
		NotAfter: time.Now().Add(24 * time.Hour), IsCA: true, BasicConstraintsValid: true, KeyUsage: x509.KeyUsageCertSign}
	caDER, _ := x509.CreateCertificate(rand.Reader, caTpl, caTpl, &caKey.PublicKey, caKey)
	ca, _ := x509.ParseCertificate(caDER)
	srvKey, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	srvTpl := &x509.Certificate{SerialNumber: big.NewInt(2), Subject: pkix.Name{CommonName: "est"}, NotBefore: time.Now().Add(-time.Hour),
		NotAfter: time.Now().Add(24 * time.Hour), IPAddresses: []net.IP{net.ParseIP("127.0.0.1")}}
	srvDER, _ := x509.CreateCertificate(rand.Reader, srvTpl, ca, &srvKey.PublicKey, caKey)

	m := estmock.New(ca, caKey, 365)
	m.AddEdge("WELD-EDGE-012", "HHI-D01-P03")
	m.AddToken("t1", "WELD-EDGE-012", 0, 0)
	m.AddToken("t2", "WELD-EDGE-012", 0, 0)
	m.AddToken("t3", "WELD-EDGE-012", 0, 0)
	ts := httptest.NewUnstartedServer(m.Handler())
	ts.TLS = m.TLSConfig()
	ts.TLS.Certificates = []tls.Certificate{{Certificate: [][]byte{srvDER}, PrivateKey: srvKey}}
	ts.Config.ErrorLog = log.New(io.Discard, "", 0)
	ts.StartTLS()
	defer ts.Close()

	roots := x509.NewCertPool()
	roots.AddCert(ca)
	c := &est.Client{Base: ts.URL, Roots: roots}
	ctx := context.Background()
	status := func(err error) int {
		var e *est.Error
		if errors.As(err, &e) {
			return e.Status
		}
		return 0
	}

	cas, err := c.CACerts(ctx)
	if err != nil || len(cas) != 1 || !cas[0].Equal(ca) {
		t.Fatalf("cacerts: %v", err)
	}
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	csr, _ := est.NewCSR(key, "WELD-EDGE-012", "")
	if _, err := c.SimpleEnroll(ctx, csr, key.Public(), "nope"); status(err) != 401 {
		t.Fatalf("unknown token: %v", err)
	}
	wrong, _ := est.NewCSR(key, "WELD-EDGE-099", "")
	if _, err := c.SimpleEnroll(ctx, wrong, key.Public(), "t1"); status(err) != 403 {
		t.Fatalf("id mismatch: %v", err)
	}
	cert, err := c.SimpleEnroll(ctx, csr, key.Public(), "t1") // 403 은 토큰을 소모하지 않는다
	if err != nil {
		t.Fatalf("enroll: %v", err)
	}
	if g, err := est.CheckIdentity(cert, "WELD-EDGE-012"); err != nil || g != "HHI-D01-P03" {
		t.Fatalf("identity: %v", err)
	}
	if _, err := c.SimpleEnroll(ctx, csr, key.Public(), "t1"); status(err) != 401 {
		t.Fatalf("reused token: %v", err)
	}
	if _, err := c.SimpleEnroll(ctx, csr, key.Public(), "t2"); status(err) != 409 {
		t.Fatalf("already issued: %v", err)
	}
	// 갱신: 현재 인증서 mTLS
	renewed, err := c.SimpleReenroll(ctx, csr, cert, key)
	if err != nil || renewed.SerialNumber.Cmp(cert.SerialNumber) == 0 {
		t.Fatalf("reenroll: %v", err)
	}
	// 신뢰하지 않는 서버 → 닿지 않는 것으로 본다 (503)
	bad := &est.Client{Base: ts.URL, Roots: x509.NewCertPool()}
	if _, err := bad.CACerts(ctx); status(err) != 503 {
		t.Fatalf("untrusted server: %v", err)
	}
	m.SetPKIDown(true)
	if _, err := c.SimpleReenroll(ctx, csr, cert, key); status(err) != 503 {
		t.Fatalf("pki down: %v", err)
	}
}

package est

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/pem"
	"math/big"
	"net/url"
	"testing"
	"time"
)

func selfSigned(t *testing.T, cn, ou, uri string) (*x509.Certificate, *ecdsa.PrivateKey) {
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	tpl := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: cn}, NotBefore: time.Now(), NotAfter: time.Now().Add(time.Hour)}
	if ou != "" {
		tpl.Subject.OrganizationalUnit = []string{ou}
	}
	if uri != "" {
		u, _ := url.Parse(uri)
		tpl.URIs = []*url.URL{u}
	}
	der, err := x509.CreateCertificate(rand.Reader, tpl, tpl, &k.PublicKey, k)
	if err != nil {
		t.Fatal(err)
	}
	c, _ := x509.ParseCertificate(der)
	return c, k
}

func TestDecodeCertsForms(t *testing.T) {
	c, _ := selfSigned(t, "WELD-EDGE-012", "", "")
	b64, err := EncodeCerts(c)
	if err != nil {
		t.Fatal(err)
	}
	der, _ := base64.StdEncoding.DecodeString(string(b64))
	// RFC 7030 은 76자마다 줄을 바꾼 base64 를 허용한다
	wrapped := ""
	for i := 0; i < len(b64); i += 76 {
		end := i + 76
		if end > len(b64) {
			end = len(b64)
		}
		wrapped += string(b64[i:end]) + "\r\n"
	}
	forms := map[string][]byte{
		"base64":         b64,
		"base64 wrapped": []byte(wrapped),
		"der":            der,
		"pem pkcs7":      pem.EncodeToMemory(&pem.Block{Type: "PKCS7", Bytes: der}),
		"pem cert":       pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: c.Raw}),
	}
	for name, body := range forms {
		got, err := DecodeCerts(body)
		if err != nil || len(got) != 1 || got[0].Subject.CommonName != "WELD-EDGE-012" {
			t.Errorf("%s: %v %v", name, err, got)
		}
	}
	if _, err := DecodeCerts([]byte("not base64 !!")); err == nil {
		t.Error("garbage must fail")
	}
	if _, err := DecodeCerts(nil); err == nil {
		t.Error("empty must fail")
	}
}

func TestCSRAndIdentity(t *testing.T) {
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	der, err := NewCSR(k, "WELD-EDGE-012", "")
	if err != nil {
		t.Fatal(err)
	}
	csr, err := x509.ParseCertificateRequest(der)
	if err != nil || csr.CheckSignature() != nil || csr.Subject.CommonName != "WELD-EDGE-012" || len(csr.URIs) != 0 {
		t.Fatalf("%v %+v", err, csr)
	}
	der, _ = NewCSR(k, "WELD-EDGE-012", "HHI-D01-P03")
	csr, _ = x509.ParseCertificateRequest(der)
	if len(csr.URIs) != 1 || csr.URIs[0].String() != "urn:iiot:HHI-D01-P03:WELD-EDGE-012" {
		t.Fatalf("%v", csr.URIs)
	}

	good, _ := selfSigned(t, "WELD-EDGE-012", "HHI-D01-P03", "urn:iiot:HHI-D01-P03:WELD-EDGE-012")
	if g, err := CheckIdentity(good, "WELD-EDGE-012"); err != nil || g != "HHI-D01-P03" {
		t.Fatalf("%v %s", err, g)
	}
	for name, c := range map[string][3]string{
		"wrong CN":  {"WELD-EDGE-013", "HHI-D01-P03", "urn:iiot:HHI-D01-P03:WELD-EDGE-012"},
		"wrong SAN": {"WELD-EDGE-012", "HHI-D01-P03", "urn:iiot:HHI-D01-P03:WELD-EDGE-013"},
		"no SAN":    {"WELD-EDGE-012", "HHI-D01-P03", ""},
		"OU != SAN": {"WELD-EDGE-012", "HHI-D01-P04", "urn:iiot:HHI-D01-P03:WELD-EDGE-012"},
	} {
		bad, _ := selfSigned(t, c[0], c[1], c[2])
		if _, err := CheckIdentity(bad, "WELD-EDGE-012"); err == nil {
			t.Errorf("%s must fail", name)
		}
	}
}

// mock-est 는 IF-5 (스펙 00 §7) 와 같은 계약의 모의 EST 서버다. 개발 CA (shared/dev-pki/out/ca.{crt,key}) 로 발급한다.
// 시험 키트 전용이다. 운영에 쓰지 않는다. 동작은 internal/estmock 에 있다.
package main

import (
	"crypto"
	"crypto/x509"
	"encoding/pem"
	"log"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/myiot/iiot-agent/internal/estmock"
)

func env(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func mustPEM(path string) []byte {
	b, err := os.ReadFile(path)
	if err != nil {
		log.Fatalf("%s: %v", path, err)
	}
	blk, _ := pem.Decode(b)
	if blk == nil {
		log.Fatalf("%s: no PEM block", path)
	}
	return blk.Bytes
}

func main() {
	ca, err := x509.ParseCertificate(mustPEM(env("EST_CA_CERT", "/pki/ca.crt")))
	if err != nil {
		log.Fatal(err)
	}
	k, err := x509.ParsePKCS8PrivateKey(mustPEM(env("EST_CA_KEY", "/pki/ca.key")))
	if err != nil {
		log.Fatal(err)
	}
	validDays, _ := strconv.ParseFloat(env("EST_VALID_DAYS", "365"), 64)
	s := estmock.New(ca, k.(crypto.Signer), validDays)
	// EST_REENROLL_LIMIT: 엣지당 1시간 simplereenroll 허용 횟수 (기본 3, C20 과 같음. 0 이면 제한 없음)
	if n, err := strconv.Atoi(env("EST_REENROLL_LIMIT", "3")); err == nil {
		s.ReenrollLimit = n
	}
	// EST_EDGES="WELD-EDGE-012:HHI-D01-P03,WELD-EDGE-013:HHI-D01-P03" (등록 목록)
	for _, e := range strings.Split(env("EST_EDGES", "WELD-EDGE-012:HHI-D01-P03"), ",") {
		if p := strings.SplitN(strings.TrimSpace(e), ":", 2); len(p) == 2 {
			s.AddEdge(p[0], p[1])
		}
	}
	// EST_TOKENS="토큰:엣지[:ttl초[:유효일수]]" (1회용 토큰)
	for _, t := range strings.Split(os.Getenv("EST_TOKENS"), ",") {
		p := strings.Split(strings.TrimSpace(t), ":")
		if len(p) < 2 {
			continue
		}
		var ttl time.Duration
		var days float64
		if len(p) > 2 {
			n, _ := strconv.Atoi(p[2])
			ttl = time.Duration(n) * time.Second
		}
		if len(p) > 3 {
			days, _ = strconv.ParseFloat(p[3], 64)
		}
		s.AddToken(p[0], p[1], ttl, days)
	}
	srv := &http.Server{Addr: env("EST_ADDR", ":8443"), Handler: s.Handler(), TLSConfig: s.TLSConfig()}
	ne, nt := s.Counts()
	log.Printf("mock EST listening on %s (edges=%d, tokens=%d)", srv.Addr, ne, nt)
	log.Fatal(srv.ListenAndServeTLS(env("EST_TLS_CERT", "/pki/est/server.crt"), env("EST_TLS_KEY", "/pki/est/server.key")))
}

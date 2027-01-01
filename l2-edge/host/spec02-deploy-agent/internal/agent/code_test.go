package agent

import (
	"context"
	"os"
	"strings"
	"testing"
)

// codePack 은 콘솔이 코드와 같이 저장해 두는, 토큰이 빠진 꾸러미다.
func (e *env) codePack() map[string]interface{} {
	p := e.pack("")
	return map[string]interface{}{"v": 1, "edgeNodeId": p.EdgeNodeID, "groupId": p.GroupID, "registry": p.Registry, "ra": p.RA, "raCaSha256": p.RaCaSha256}
}

func TestNormalizeSite(t *testing.T) {
	for in, want := range map[string]string{
		"10.30.1.10":                 "https://10.30.1.10:8443",
		" est.p03.local ":            "https://est.p03.local:8443",
		"est.p03.local:9443":         "https://est.p03.local:9443",
		"https://est.p03.local:8443": "https://est.p03.local:8443",
		"https://est.p03.local/":     "https://est.p03.local:8443",
	} {
		if got, err := NormalizeSite(in); err != nil || got != want {
			t.Errorf("%q: got %q %v, want %q", in, got, err, want)
		}
	}
	for _, bad := range []string{"", "http://est.p03.local", "https://"} {
		if _, err := NormalizeSite(bad); err == nil {
			t.Errorf("%q: want error", bad)
		}
	}
}

// 등록 코드: 사이트 주소 + 코드만으로 꾸러미를 받아 등록한다. 틀린 코드는 10, 코드는 등록이 끝나면 닫힌다(409).
func TestEnrollWithCode(t *testing.T) {
	e := newEnv(t)
	e.pushConfig(edgeConfig(edge, "ring-25", "core, vendor-x"), true)
	e.pushBundle("ring-25", compose("v1"), "1.0.0", true)
	e.est.AddCode("K7QF-2M9P", edge, e.codePack(), 0)
	ctx := context.Background()
	site := strings.TrimPrefix(e.estURL, "https://") // 사람이 치는 모양: 127.0.0.1:포트

	if _, err := e.a.FetchPack(ctx, site, "ZZZZ-9999"); CodeOf(err) != ExitToken {
		t.Fatalf("wrong code: want 10, got %v", err)
	}
	if _, err := e.a.FetchPack(ctx, "127.0.0.1:1", "K7QF-2M9P"); CodeOf(err) != ExitPKI {
		t.Fatalf("unreachable: want 12, got %v", err)
	}
	if e.a.EnrolledAs() != "" {
		t.Fatal("not enrolled yet")
	}

	p, err := e.a.FetchPack(ctx, site, " k7qf 2m9p ") // 소문자·공백도 같은 코드
	if err != nil {
		t.Fatal(err)
	}
	if p.EdgeNodeID != edge || p.Token == "" || p.RA != e.estURL {
		t.Fatalf("pack: %s", p)
	}
	already, checks, err := e.a.EnrollWithPack(ctx, p, "-", EnrollOpts{PlainHTTP: true, HealthGateSeconds: 1})
	if err != nil || already {
		t.Fatalf("enroll: already=%v err=%v\n%s", already, err, PreflightText(checks))
	}
	if e.a.EnrolledAs() != edge {
		t.Fatalf("enrolled as %q", e.a.EnrolledAs())
	}
	// 등록이 끝난 엣지의 코드는 더 못 쓴다
	if _, err := e.a.FetchPack(ctx, site, "K7QF-2M9P"); CodeOf(err) != ExitPKI || !strings.Contains(err.Error(), "409") {
		t.Fatalf("after enroll: want 12 (409), got %v", err)
	}
}

// 신뢰 앵커로 이어지지 않는 서버에는 코드를 보내지 않는다. 꾸러미의 RA 이름이 서버 인증서와 다르면 중단한다.
func TestFetchPackTrust(t *testing.T) {
	e := newEnv(t)
	site := strings.TrimPrefix(e.estURL, "https://")
	ctx := context.Background()

	bad := e.codePack()
	bad["ra"] = "https://other.example:8443"
	e.est.AddCode("AAAA-2222", edge, bad, 0)
	if _, err := e.a.FetchPack(ctx, site, "AAAA-2222"); CodeOf(err) != ExitPKI || !strings.Contains(err.Error(), "RA 이름") {
		t.Fatalf("ra name mismatch: want 12, got %v", err)
	}

	// 다른 CA 를 신뢰 앵커로 둔 PC: 연결 단계에서 끊는다 (코드 미전송 → 서버의 교환 횟수가 늘지 않는다)
	other := newEnv(t)
	e.est.AddCode("BBBB-3333", edge, e.codePack(), 0)
	if _, err := other.a.FetchPack(ctx, site, "BBBB-3333"); CodeOf(err) != ExitPKI || !strings.Contains(err.Error(), "신뢰 앵커") {
		t.Fatalf("untrusted server: want 12, got %v", err)
	}
	if _, err := e.a.FetchPack(ctx, site, "BBBB-3333"); err != nil {
		t.Fatalf("trusted: %v", err)
	}
}

func TestSiteHintAndAuditRedactsCode(t *testing.T) {
	e := newEnv(t)
	if e.a.SiteHint() != "" {
		t.Fatal("no hint expected")
	}
	os.WriteFile(e.a.P.SiteFile(), []byte("# 사이트 주소\n10.30.1.10\n"), 0o644)
	if got := e.a.SiteHint(); got != "10.30.1.10" {
		t.Fatalf("hint %q", got)
	}
	got := strings.Join(SanitizeArgs([]string{"enroll", "--site", "10.30.1.10", "--code", "K7QF-2M9P", "-code=K7QF-2M9P"}), " ")
	if strings.Contains(got, "K7QF") {
		t.Fatalf("code leaked into audit args: %s", got)
	}
}

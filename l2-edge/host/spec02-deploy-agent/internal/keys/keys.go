// Package keys 는 엣지 개인키 공급자다 (스펙 02 §6.1, §7).
// 운영 모드는 TPM 2.0 (/dev/tpmrm0) 만 허용하고 키를 파일로 내보내는 기능이 없다.
// --dev 에서만 PEM 파일 키 (/etc/iiot/certs/edge.key, PKCS#8) 를 쓴다 (CONVENTIONS §6).
package keys

import (
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/pem"
	"errors"
	"fmt"
	"os"

	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/paths"
)

var ErrNoTPM = errors.New("TPM device /dev/tpmrm0 not found (production mode requires TPM 2.0)")
var ErrTPMUnsupported = errors.New("TPM PKCS#11 key provider is not built into this binary (1차 개발 범위 밖)")

type Provider interface {
	// Load 는 이미 있는 키를 연다. 없으면 os.ErrNotExist.
	Load() (crypto.Signer, error)
	// Generate 는 ECDSA P-256 키를 새로 만든다.
	Generate() (crypto.Signer, error)
	// Ref 는 /etc/iiot/certs/key.ref 에 적을 키 참조다 (비밀 아님).
	Ref() string
}

func Open(p paths.Paths, dev bool) (Provider, error) {
	if dev {
		return &fileKey{path: p.EdgeKey()}, nil
	}
	if _, err := os.Stat(p.TPMDevice()); err != nil {
		return nil, ErrNoTPM
	}
	return nil, ErrTPMUnsupported
}

type fileKey struct{ path string }

func (f *fileKey) Ref() string { return "file:" + f.path }

func (f *fileKey) Load() (crypto.Signer, error) {
	b, err := os.ReadFile(f.path)
	if err != nil {
		return nil, err
	}
	blk, _ := pem.Decode(b)
	if blk == nil {
		return nil, fmt.Errorf("edge key: no PEM block")
	}
	k, err := x509.ParsePKCS8PrivateKey(blk.Bytes)
	if err != nil {
		return nil, fmt.Errorf("edge key: %w", err)
	}
	s, ok := k.(crypto.Signer)
	if !ok {
		return nil, fmt.Errorf("edge key: not a signing key")
	}
	return s, nil
}

func (f *fileKey) Generate() (crypto.Signer, error) {
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	der, err := x509.MarshalPKCS8PrivateKey(k)
	if err != nil {
		return nil, err
	}
	// 컨테이너 사용자(C03)가 읽을 수 있게 개발 PKI 와 같은 권한을 준다 (dev 전용).
	if err := config.WriteFileAtomic(f.path, pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}), 0o644); err != nil {
		return nil, err
	}
	return k, nil
}

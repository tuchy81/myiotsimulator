// Package testvectors 는 계약 공용 시험 벡터 디렉터리(shared/spec00-contract/schemas/test-vectors)를 찾는다 (B16, S0-20·S0-21).
// 환경변수 IIOT_TEST_VECTORS 가 있으면 그 경로, 없으면 현재 디렉터리에서 위로 올라가며 찾는다
// (저장소 안에서 go test, Dockerfile test 단계는 /shared 로 복사해 둔다).
package testvectors

import (
	"fmt"
	"os"
	"path/filepath"
)

const rel = "shared/spec00-contract/schemas/test-vectors"

// Dir 은 벡터 디렉터리 경로다.
func Dir() (string, error) {
	if d := os.Getenv("IIOT_TEST_VECTORS"); d != "" {
		return d, nil
	}
	wd, err := os.Getwd()
	if err != nil {
		return "", err
	}
	for d := wd; ; d = filepath.Dir(d) {
		p := filepath.Join(d, rel)
		if st, err := os.Stat(p); err == nil && st.IsDir() {
			return p, nil
		}
		if filepath.Dir(d) == d {
			return "", fmt.Errorf("%s not found above %s (set IIOT_TEST_VECTORS)", rel, wd)
		}
	}
}

// Package version 은 에이전트 버전과 minAgentVer 비교를 담는다 (스펙 02 §6.2).
package version

import (
	"fmt"
	"strconv"
	"strings"
)

// Version 은 에이전트 버전이다. 빌드 스크립트(Dockerfile, packaging/build-deb.sh)는 이 줄에서 기본 버전을 읽는다 (감사 B-01).
// 빌드 때 -ldflags "-X .../version.Version=2.1.1" 으로 바꿀 수 있다. 형식을 바꾸지 않는다: `var Version = "x.y.z"`.
var Version = "2.1.0"

func parse(v string) ([3]int, error) {
	var out [3]int
	v = strings.TrimPrefix(strings.TrimSpace(v), "v")
	if i := strings.IndexAny(v, "-+"); i >= 0 {
		v = v[:i]
	}
	parts := strings.Split(v, ".")
	if len(parts) == 0 || len(parts) > 3 || v == "" {
		return out, fmt.Errorf("invalid version %q", v)
	}
	for i, p := range parts {
		n, err := strconv.Atoi(p)
		if err != nil || n < 0 {
			return out, fmt.Errorf("invalid version %q", v)
		}
		out[i] = n
	}
	return out, nil
}

// Compare 는 a<b 이면 -1, 같으면 0, a>b 이면 1.
func Compare(a, b string) (int, error) {
	pa, err := parse(a)
	if err != nil {
		return 0, err
	}
	pb, err := parse(b)
	if err != nil {
		return 0, err
	}
	for i := 0; i < 3; i++ {
		if pa[i] < pb[i] {
			return -1, nil
		}
		if pa[i] > pb[i] {
			return 1, nil
		}
	}
	return 0, nil
}

// Satisfies 는 현재 에이전트 버전이 minAgentVer 이상인지 본다. 빈 값은 통과.
func Satisfies(minAgentVer string) (bool, error) {
	if strings.TrimSpace(minAgentVer) == "" {
		return true, nil
	}
	c, err := Compare(Version, minAgentVer)
	return c >= 0, err
}

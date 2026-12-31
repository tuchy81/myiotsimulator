package connschema

import (
	"encoding/json"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"

	"github.com/myiot/iiot-agent/internal/testvectors"
)

type vector struct {
	Name         string          `json:"name"`
	ProfileValid bool            `json:"profileValid"`
	Schema       json.RawMessage `json:"schema"`
	Cases        []struct {
		Name       string          `json:"name"`
		Value      json.RawMessage `json:"value"`
		ErrorPaths []string        `json:"errorPaths"`
	} `json:"cases"`
}

// errPath 는 "경로: 사유" 의 경로 부분이다. 경로에 ": " 가 들어가지 않는다고 본다 (벡터 README).
func errPath(e string) string {
	if i := strings.Index(e, ": "); i >= 0 {
		return e[:i]
	}
	return e
}

func uniq(xs []string) []string {
	m := map[string]bool{}
	var out []string
	for _, x := range xs {
		if !m[x] {
			m[x] = true
			out = append(out, x)
		}
	}
	sort.Strings(out)
	return out
}

// S0-21: 계약 공용 벡터 test-vectors/connector-schema/*.json 을 Java ConnectorSchema 와 똑같이 통과한다.
func TestVectors(t *testing.T) {
	dir, err := testvectors.Dir()
	if err != nil {
		t.Fatal(err)
	}
	files, _ := filepath.Glob(filepath.Join(dir, "connector-schema", "*.json"))
	if len(files) == 0 {
		t.Fatalf("no vectors in %s", dir)
	}
	for _, f := range files {
		raw, err := os.ReadFile(f)
		if err != nil {
			t.Fatal(err)
		}
		var v vector
		if err := json.Unmarshal(raw, &v); err != nil {
			t.Fatalf("%s: %v", f, err)
		}
		t.Run(filepath.Base(f), func(t *testing.T) {
			s, err := Parse(v.Schema)
			if !v.ProfileValid {
				if err == nil {
					t.Fatalf("%s: schema must violate profile v1", v.Name)
				}
				return
			}
			if err != nil {
				t.Fatalf("%s: %v", v.Name, err)
			}
			for _, c := range v.Cases {
				errs, err := s.ValidateJSON(c.Value, "$")
				if err != nil {
					t.Fatal(err)
				}
				var got []string
				for _, e := range errs {
					got = append(got, errPath(e))
				}
				g, w := uniq(got), uniq(c.ErrorPaths)
				if strings.Join(g, "|") != strings.Join(w, "|") {
					t.Errorf("%s / %s: got %v want %v (errors %v)", v.Name, c.Name, g, w, errs)
				}
			}
		})
	}
}

func TestProfileErrorsAndMessages(t *testing.T) {
	if e := ProfileErrors([]byte(`{"type":"object","format":"x","minLength":1.5}`)); len(e) != 1 ||
		!strings.Contains(e[0], "keyword 'format' is not in profile v1") || !strings.Contains(e[0], "minLength must be a non-negative integer") {
		t.Fatalf("%v", e)
	}
	s, err := Parse([]byte(`{"type":"object","properties":{"params":{"type":"object","properties":{"security":{"enum":["none","basic256sha256"]}}}}}`))
	if err != nil {
		t.Fatal(err)
	}
	e := s.Validate(map[string]interface{}{"params": map[string]interface{}{"security": "x"}}, "devices[PLC-03]")
	if len(e) != 1 || e[0] != "devices[PLC-03].params.security: must be one of [none, basic256sha256]" {
		t.Fatalf("%v", e)
	}
	// YAML 에서 읽은 int·float 도 같은 수 규칙
	s2, _ := Parse([]byte(`{"properties":{"port":{"type":"integer","maximum":65535}}}`))
	if e := s2.Validate(map[string]interface{}{"port": 502.0}, "$"); len(e) != 0 {
		t.Fatalf("%v", e)
	}
	if e := s2.Validate(map[string]interface{}{"port": 70000}, "$"); len(e) != 1 {
		t.Fatalf("%v", e)
	}
}

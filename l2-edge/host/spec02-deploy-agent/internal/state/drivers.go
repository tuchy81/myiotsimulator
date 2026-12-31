package state

import (
	"encoding/json"
	"sort"
	"strings"
)

// DriverSet 은 드라이버 이름 → 팩 다이제스트 목록이다. 비교할 수 있게 정렬된 문자열 "name=sha256:…,name2=…" 로 담고,
// state.json 에는 객체 {name: digest} 로 쓴다 (INTERFACES §1.3).
type DriverSet string

func NewDriverSet(m map[string]string) DriverSet {
	names := make([]string, 0, len(m))
	for n, d := range m {
		if n != "" && d != "" {
			names = append(names, n)
		}
	}
	sort.Strings(names)
	parts := make([]string, 0, len(names))
	for _, n := range names {
		parts = append(parts, n+"="+m[n])
	}
	return DriverSet(strings.Join(parts, ","))
}

func (d DriverSet) Map() map[string]string {
	m := map[string]string{}
	if d == "" {
		return m
	}
	for _, p := range strings.Split(string(d), ",") {
		if kv := strings.SplitN(p, "=", 2); len(kv) == 2 {
			m[kv[0]] = kv[1]
		}
	}
	return m
}

func (d DriverSet) Get(name string) string { return d.Map()[name] }

// Names 는 이름 목록 (정렬).
func (d DriverSet) Names() []string {
	var out []string
	for n := range d.Map() {
		out = append(out, n)
	}
	sort.Strings(out)
	return out
}

func (d DriverSet) With(name, digest string) DriverSet {
	m := d.Map()
	if digest == "" {
		delete(m, name)
	} else {
		m[name] = digest
	}
	return NewDriverSet(m)
}

func (d DriverSet) MarshalJSON() ([]byte, error) { return json.Marshal(d.Map()) }

func (d *DriverSet) UnmarshalJSON(b []byte) error {
	if string(b) == "null" {
		*d = ""
		return nil
	}
	var m map[string]string
	if err := json.Unmarshal(b, &m); err != nil {
		return err
	}
	*d = NewDriverSet(m)
	return nil
}

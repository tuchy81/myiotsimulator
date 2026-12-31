// Package connschema 는 커넥터 스키마 프로파일 v1 검증기다 (B16-2, D-5).
// 계약 라이브러리의 com.myiot.contracts.connector.ConnectorSchema (Java) 와 같은 규칙이고,
// 둘 다 shared/spec00-contract/schemas/test-vectors/connector-schema/ 벡터를 통과한다.
// 정의: shared/spec00-contract/schemas/connector-schema-profile-v1.md.
//
// 값은 JSON 으로 한 번 바꾼 뒤(json.Number 유지) 검사한다. 그래서 YAML 에서 읽은 값도 Java 와 같은 수 규칙
// (integer 는 소수부 0 인 수 포함, enum·const 의 수는 값으로 비교) 을 따른다.
package connschema

import (
	"bytes"
	"encoding/json"
	"fmt"
	"math/big"
	"regexp"
	"sort"
	"strings"
	"unicode/utf8"
)

// Keywords 는 검사에 쓰는 키워드다 (ConnectorSchema.KEYWORDS).
var Keywords = set("type", "properties", "required", "additionalProperties", "enum", "const",
	"pattern", "minimum", "maximum", "minLength", "maxLength", "items", "minItems", "maxItems", "anyOf", "oneOf", "not")

// Annotations 는 무시하는 주석 키워드다 (ConnectorSchema.ANNOTATIONS).
var Annotations = set("$schema", "$id", "title", "description", "examples", "default", "$comment")

var types = set("object", "array", "string", "integer", "number", "boolean", "null")

func set(xs ...string) map[string]bool {
	m := map[string]bool{}
	for _, x := range xs {
		m[x] = true
	}
	return m
}

// Schema 는 프로파일 검사를 통과한 스키마다.
type Schema struct {
	root interface{}
	res  map[string]*regexp.Regexp
}

// decode 는 JSON 을 수를 json.Number 로 둔 채 읽는다.
func decode(b []byte) (interface{}, error) {
	d := json.NewDecoder(bytes.NewReader(b))
	d.UseNumber()
	var v interface{}
	if err := d.Decode(&v); err != nil {
		return nil, err
	}
	if d.More() {
		return nil, fmt.Errorf("trailing data after JSON value")
	}
	return v, nil
}

// Parse 는 스키마 문자열을 읽고 프로파일을 지키는지 검사한다. 어기면 사유를 모은 오류.
func Parse(data []byte) (*Schema, error) {
	n, err := decode(data)
	if err != nil {
		return nil, fmt.Errorf("connector schema is not valid JSON: %v", err)
	}
	s := &Schema{root: n, res: map[string]*regexp.Regexp{}}
	var errs []string
	s.checkSchema(n, "#", &errs)
	if len(errs) > 0 {
		return nil, fmt.Errorf("connector schema violates profile v1: %s", strings.Join(errs, "; "))
	}
	return s, nil
}

// ProfileErrors 는 프로파일 위반 목록이다 (비어 있으면 통과).
func ProfileErrors(data []byte) []string {
	if _, err := Parse(data); err != nil {
		return []string{err.Error()}
	}
	return nil
}

// ---- 프로파일 검사 ----

func (sc *Schema) checkSchema(s interface{}, at string, errs *[]string) {
	add := func(f string, a ...interface{}) { *errs = append(*errs, at+": "+fmt.Sprintf(f, a...)) }
	if _, ok := s.(bool); ok {
		return
	}
	m, ok := s.(map[string]interface{})
	if !ok {
		add("schema must be an object or boolean")
		return
	}
	for _, k := range sortedKeys(m) {
		if !Keywords[k] && !Annotations[k] {
			add("keyword '%s' is not in profile v1", k)
		}
	}
	if t, ok := m["type"]; ok {
		switch tv := t.(type) {
		case string:
			if !types[tv] {
				add("unknown type %s", tv)
			}
		case []interface{}:
			for _, x := range tv {
				if xs, ok := x.(string); !ok || !types[xs] {
					add("unknown type %s", jsonText(x))
				}
			}
		default:
			add("type must be string or array")
		}
	}
	if p, ok := m["properties"]; ok {
		pm, ok := p.(map[string]interface{})
		if !ok {
			add("properties must be an object")
		} else {
			for _, k := range sortedKeys(pm) {
				sc.checkSchema(pm[k], at+"/properties/"+k, errs)
			}
		}
	}
	if r, ok := m["required"]; ok {
		if l, ok := r.([]interface{}); !ok || !allText(l) {
			add("required must be a string array")
		}
	}
	if ap, ok := m["additionalProperties"]; ok {
		if _, ok := ap.(bool); !ok {
			add("additionalProperties must be boolean in profile v1")
		}
	}
	if e, ok := m["enum"]; ok {
		if _, ok := e.([]interface{}); !ok {
			add("enum must be an array")
		}
	}
	if p, ok := m["pattern"]; ok {
		ps, ok := p.(string)
		if !ok {
			add("pattern must be a string")
		} else if re, err := regexp.Compile(ps); err != nil {
			add("bad pattern %v", err)
		} else {
			sc.res[ps] = re
		}
	}
	for _, k := range []string{"minimum", "maximum"} {
		if v, ok := m[k]; ok {
			if _, ok := v.(json.Number); !ok {
				add("%s must be a number", k)
			}
		}
	}
	for _, k := range []string{"minLength", "maxLength", "minItems", "maxItems"} {
		if v, ok := m[k]; ok {
			if n, ok := integral(v); !ok || n < 0 {
				add("%s must be a non-negative integer", k)
			}
		}
	}
	if it, ok := m["items"]; ok {
		sc.checkSchema(it, at+"/items", errs)
	}
	for _, k := range []string{"anyOf", "oneOf"} {
		if v, ok := m[k]; ok {
			l, ok := v.([]interface{})
			if !ok || len(l) == 0 {
				add("%s must be a non-empty array", k)
			} else {
				for i, x := range l {
					sc.checkSchema(x, fmt.Sprintf("%s/%s/%d", at, k, i), errs)
				}
			}
		}
	}
	if n, ok := m["not"]; ok {
		sc.checkSchema(n, at+"/not", errs)
	}
}

func allText(l []interface{}) bool {
	for _, x := range l {
		if _, ok := x.(string); !ok {
			return false
		}
	}
	return true
}

// integral 은 Jackson isIntegralNumber 처럼 소수점·지수 없이 적힌 정수만 받는다.
func integral(v interface{}) (int64, bool) {
	n, ok := v.(json.Number)
	if !ok || strings.ContainsAny(string(n), ".eE") {
		return 0, false
	}
	i, err := n.Int64()
	return i, err == nil
}

// ---- 값 검사 ----

// Normalize 는 Go 값(YAML 에서 읽은 map 등)을 검사용 JSON 트리로 바꾼다.
func Normalize(v interface{}) (interface{}, error) {
	b, err := json.Marshal(v)
	if err != nil {
		return nil, err
	}
	return decode(b)
}

// Validate 는 값을 검사한다. path 는 오류 앞에 붙는 경로 (예 "devices[PLC-03]"). 오류 형식 "{경로}: {사유}".
func (sc *Schema) Validate(value interface{}, path string) []string {
	v, err := Normalize(value)
	if err != nil {
		return []string{path + ": value is not JSON-compatible: " + err.Error()}
	}
	var errs []string
	sc.check(sc.root, v, path, &errs)
	return errs
}

// ValidateJSON 은 JSON 문서 그대로를 검사한다 (시험 벡터).
func (sc *Schema) ValidateJSON(data []byte, path string) ([]string, error) {
	v, err := decode(data)
	if err != nil {
		return nil, err
	}
	var errs []string
	sc.check(sc.root, v, path, &errs)
	return errs, nil
}

func (sc *Schema) re(p string) *regexp.Regexp {
	if r, ok := sc.res[p]; ok {
		return r
	}
	r := regexp.MustCompile(p)
	sc.res[p] = r
	return r
}

func (sc *Schema) check(s, v interface{}, path string, errs *[]string) {
	add := func(f string, a ...interface{}) { *errs = append(*errs, fmt.Sprintf(f, a...)) }
	if b, ok := s.(bool); ok {
		if !b {
			add("%s: not allowed", path)
		}
		return
	}
	m, _ := s.(map[string]interface{})
	if t, ok := m["type"]; ok {
		match := false
		if ts, ok := t.(string); ok {
			match = isType(v, ts)
		} else if tl, ok := t.([]interface{}); ok {
			for _, x := range tl {
				xs, _ := x.(string)
				match = match || isType(v, xs)
			}
		}
		if !match {
			add("%s: must be %s", path, jsonText(t))
			return
		}
	}
	if c, ok := m["const"]; ok && !equal(c, v) {
		add("%s: must be %s", path, jsonText(c))
	}
	if e, ok := m["enum"]; ok {
		in := false
		el, _ := e.([]interface{})
		for _, x := range el {
			in = in || equal(x, v)
		}
		if !in {
			add("%s: must be one of %s", path, enumText(el))
		}
	}
	if str, ok := v.(string); ok {
		n := int64(utf8.RuneCountInString(str))
		if ml, ok := m["minLength"]; ok {
			if x, _ := integral(ml); n < x {
				add("%s: shorter than %d", path, x)
			}
		}
		if ml, ok := m["maxLength"]; ok {
			if x, _ := integral(ml); n > x {
				add("%s: longer than %d", path, x)
			}
		}
		if p, ok := m["pattern"].(string); ok && !sc.re(p).MatchString(str) {
			add("%s: does not match %s", path, p)
		}
	}
	if num, ok := v.(json.Number); ok {
		if mn, ok := m["minimum"].(json.Number); ok && cmpNum(num, mn) < 0 {
			add("%s: less than %s", path, mn)
		}
		if mx, ok := m["maximum"].(json.Number); ok && cmpNum(num, mx) > 0 {
			add("%s: greater than %s", path, mx)
		}
	}
	if obj, ok := v.(map[string]interface{}); ok {
		props, _ := m["properties"].(map[string]interface{})
		if r, ok := m["required"].([]interface{}); ok {
			for _, x := range r {
				k, _ := x.(string)
				if val, has := obj[k]; !has || val == nil {
					add("%s.%s: is required", path, k)
				}
			}
		}
		ap, hasAP := m["additionalProperties"].(bool)
		for _, k := range sortedKeys(obj) {
			if ps, ok := props[k]; ok {
				sc.check(ps, obj[k], path+"."+k, errs)
			} else if hasAP && !ap {
				add("%s.%s: is not allowed", path, k)
			}
		}
	}
	if arr, ok := v.([]interface{}); ok {
		if mi, ok := m["minItems"]; ok {
			if x, _ := integral(mi); int64(len(arr)) < x {
				add("%s: fewer than %d items", path, x)
			}
		}
		if mi, ok := m["maxItems"]; ok {
			if x, _ := integral(mi); int64(len(arr)) > x {
				add("%s: more than %d items", path, x)
			}
		}
		if it, ok := m["items"]; ok {
			for i, x := range arr {
				sc.check(it, x, path+"["+itemKey(x, i)+"]", errs)
			}
		}
	}
	if l, ok := m["anyOf"].([]interface{}); ok {
		any := false
		for _, x := range l {
			var e []string
			sc.check(x, v, path, &e)
			any = any || len(e) == 0
		}
		if !any {
			add("%s: must match at least one of anyOf", path)
		}
	}
	if l, ok := m["oneOf"].([]interface{}); ok {
		n := 0
		for _, x := range l {
			var e []string
			sc.check(x, v, path, &e)
			if len(e) == 0 {
				n++
			}
		}
		if n != 1 {
			add("%s: must match exactly one of oneOf (matched %d)", path, n)
		}
	}
	if nt, ok := m["not"]; ok {
		var e []string
		sc.check(nt, v, path, &e)
		if len(e) == 0 {
			add("%s: must not match not", path)
		}
	}
}

// itemKey 는 배열 원소의 경로 표시다: tag·deviceId 가 있으면 그 값, 없으면 번호.
func itemKey(x interface{}, i int) string {
	if o, ok := x.(map[string]interface{}); ok {
		for _, k := range []string{"tag", "deviceId"} {
			if v, ok := o[k]; ok && v != nil {
				return asText(v)
			}
		}
	}
	return fmt.Sprint(i)
}

func asText(v interface{}) string {
	switch t := v.(type) {
	case string:
		return t
	case json.Number:
		return string(t)
	case bool:
		return fmt.Sprint(t)
	}
	return ""
}

func rat(n json.Number) *big.Rat {
	r, ok := new(big.Rat).SetString(string(n))
	if !ok {
		return new(big.Rat)
	}
	return r
}

func cmpNum(a, b json.Number) int { return rat(a).Cmp(rat(b)) }

func isType(v interface{}, t string) bool {
	switch t {
	case "object":
		_, ok := v.(map[string]interface{})
		return ok
	case "array":
		_, ok := v.([]interface{})
		return ok
	case "string":
		_, ok := v.(string)
		return ok
	case "integer":
		n, ok := v.(json.Number)
		return ok && rat(n).IsInt()
	case "number":
		_, ok := v.(json.Number)
		return ok
	case "boolean":
		_, ok := v.(bool)
		return ok
	case "null":
		return v == nil
	}
	return false
}

// equal 은 값 비교다. 수는 값으로 비교한다 (1 == 1.0).
func equal(a, b interface{}) bool {
	switch x := a.(type) {
	case json.Number:
		y, ok := b.(json.Number)
		return ok && cmpNum(x, y) == 0
	case map[string]interface{}:
		y, ok := b.(map[string]interface{})
		if !ok || len(x) != len(y) {
			return false
		}
		for k, xv := range x {
			yv, ok := y[k]
			if !ok || !equal(xv, yv) {
				return false
			}
		}
		return true
	case []interface{}:
		y, ok := b.([]interface{})
		if !ok || len(x) != len(y) {
			return false
		}
		for i := range x {
			if !equal(x[i], y[i]) {
				return false
			}
		}
		return true
	case nil:
		return b == nil
	default:
		return a == b
	}
}

func jsonText(v interface{}) string {
	b, err := json.Marshal(v)
	if err != nil {
		return fmt.Sprint(v)
	}
	return string(b)
}

func enumText(l []interface{}) string {
	out := make([]string, 0, len(l))
	for _, x := range l {
		if s, ok := x.(string); ok {
			out = append(out, s)
		} else {
			out = append(out, jsonText(x))
		}
	}
	return "[" + strings.Join(out, ", ") + "]"
}

func sortedKeys(m map[string]interface{}) []string {
	out := make([]string, 0, len(m))
	for k := range m {
		out = append(out, k)
	}
	sort.Strings(out)
	return out
}

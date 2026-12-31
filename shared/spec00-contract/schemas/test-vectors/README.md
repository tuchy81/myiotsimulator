# 공용 시험 벡터 (계약 2.0, B16)

Java(계약 `ContractV20Test`)와 Go(C15 `internal/connschema`, `internal/edgeconfig`)가 **같은 벡터**를 통과해야 한다.

## connector-schema/*.json — 커넥터 스키마 프로파일 v1 (B16-2)

```json
{ "name": "…",
  "schema": { … },                 // 검사할 스키마
  "profileValid": true,            // false면 스키마 자체가 프로파일 위반 (cases 없음)
  "cases": [ { "name": "…", "value": { … }, "errorPaths": ["$.params.security"] } ] }
```

- 값 검사는 경로 `$`에서 시작한다. 오류 경로 규칙: 객체 속성 `.{키}`, 배열 원소 `[{tag 또는 deviceId 값, 없으면 번호}]`. `required` 위반은 `{객체 경로}.{빠진 키}`.
- `errorPaths`는 오류 경로의 **집합**이다 (순서·중복 무시). 빈 배열이면 통과해야 한다. 사유 문구는 비교하지 않는다.

## migrate/NNN-*.in.yaml / .out.yaml / .problems — v1 → v2 변환 (B16-1)

- `.out.yaml`은 기대 결과. YAML을 읽어 **트리로** 비교한다 (키 순서·따옴표 무시).
- `.problems`는 기대 문제 수 한 줄 (예: `0`). 변환 결과가 같고 문제 수가 같아야 한다.

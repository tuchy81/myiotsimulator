# 커넥터 스키마 프로파일 v1 (계약 2.0, B16-2)

팩(수집 드라이버·명령 링크)의 `schema/connector.schema.json`은 JSON Schema(2020-12)의 **아래 부분집합만** 쓴다.
검증기는 Java `com.myiot.contracts.connector.ConnectorSchema`와 Go `internal/connschema` 두 벌이고, `test-vectors/connector-schema/`를 똑같이 통과한다.

## 검사 대상

| 팩 | 검사하는 JSON 객체 |
|---|---|
| 수집 드라이버 | 장치 1대: `deviceId`, `connector`, `endpoint`, `scanIntervalMs`, `params`, `tags[]`(`tag`, `type`, `engUnit`, `addr`, `params`). `command`는 빼고 넘긴다. 값이 없는(null) 필드는 넘기지 않는다 |
| 명령 링크 | `{ "endpoint": 장치 endpoint, "base": command.base, "params": command.params, "deviceParams": 장치 params }`. 링크 스키마는 `deviceParams`를 `additionalProperties: false`로 막지 않는다 (드라이버가 정한 장치 키가 들어 있다) |

## 허용 키워드

| 키워드 | 규칙 |
|---|---|
| `type` | 문자열 또는 배열. `object`, `array`, `string`, `integer`(소수부 0인 수 포함), `number`, `boolean`, `null` |
| `properties`, `required` | `required` 위반은 값이 없거나 null일 때 |
| `additionalProperties` | **불리언만**. `false`면 `properties`에 없는 키를 거부 |
| `enum`, `const` | 수는 값으로 비교 (`1` = `1.0`) |
| `pattern` | 부분 일치 (`^`·`$`로 고정). Java·Go 공통 문법만 쓴다: 문자 클래스, 수량자, `^ $ | ( )`. 역참조·전후방 탐색 금지 |
| `minimum`, `maximum` | 포함 경계 |
| `minLength`, `maxLength` | 코드 포인트 수 |
| `items`, `minItems`, `maxItems` | `items`는 스키마 하나 (튜플 형식 없음) |
| `anyOf`, `oneOf`, `not` | |
| 무시 | `$schema`, `$id`, `title`, `description`, `examples`, `default`, `$comment` |

그 밖의 키워드(`$ref`, `$defs`, `if`/`then`/`else`, `format`, `dependentRequired`, `patternProperties`, `exclusiveMinimum` 등)를 쓰면 **스키마 자체를 거부**한다.

## 오류 경로

`{시작 경로}`에서 객체 속성은 `.{키}`, 배열 원소는 `[{원소의 tag 또는 deviceId, 없으면 번호}]`. 예: `devices[PLC-03].tags[weld/current].addr: does not match ^[0-9]+$`.
`anyOf`·`oneOf`·`not` 실패는 그 키워드가 걸린 객체 경로에 하나만 낸다.

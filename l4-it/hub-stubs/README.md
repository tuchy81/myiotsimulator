# 허브 stub (C09 · UNS · AAS)

아키텍처 v1.0에서 2차 이후 범위인 허브 서비스의 자리를 메우는 stub이다. 1차 구간(설비 → 엣지 → DMZ → Kafka)의 끝에서 값이 자산 키, UNS 경로, AAS 참조로 바뀌는 모습만 보여준다. 운영용이 아니다.

| 자리 | stub이 하는 일 | 하지 않는 일 |
|---|---|---|
| C09 수집 | `iiot.raw.*`·`iiot.device.birth.*`를 읽어 alias를 이름으로 풀고 `iiot.std.{site}`에 StdRecord를 쓴다. 바인딩 없는 것은 `iiot.unmapped.{site}`, 풀 수 없는 것은 `iiot.dlq.{site}` | 미매핑 재처리, `iiot.registry.change` |
| C13 레지스트리 | 정적 파일 [config/bindings.yaml](config/bindings.yaml) | DB, 변경 이벤트 |
| C14 싱크 | 자산·메트릭별 최신값을 메모리에 둔다 | 시계열 DB |
| C16 → C17 UNS | UNS 경로별 현재값을 메모리에 두고 REST로 보여준다 | MQTT 브로커, `iiot.uns.state` |
| C18 → C19 AAS | Shell `urn:hhi:aas:{assetId}` / Submodel `OperationalData` / Property | AAS 표준 API 전체, 이력 |

- Kafka 주체는 `c09-ingest` (인증서 `shared/dev-pki/out/kafka-clients/c09-ingest`), 컨슈머 그룹은 `c09-ingest-stub`, `c16-uns-stub`.
- 화면: http://localhost:3003 (2초마다 갱신). API: `/api/overview`, `/api/std/latest`, `/api/uns`, `/api/aas/shells`, `/api/aas/shells/{id}/submodels/OperationalData`.

## 실행

Kafka(스펙 05)가 떠 있는 상태에서:

```bash
docker compose -f l4-it/hub-stubs/deploy/compose.yaml up -d --build
```

## 테스트

```bash
docker build -f build-support/docker/java.Dockerfile --target test --build-arg SPEC_DIR=l4-it/hub-stubs --build-arg MODULE=hub-stub .
```

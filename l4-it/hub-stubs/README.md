# 허브 stub (C09 · UNS · AAS)

아키텍처 v2.5(`docs/specs-v2.3/iiot-platform-architecture.md` §9.2)의 허브 서비스 가운데 아직 만들지 않은 자리를 메우는 stub이다. 1차 구간(설비 → 엣지 → DMZ → Kafka)의 끝에서 값이 자산 키, UNS 경로, AAS 참조로 바뀌는 모습만 보여준다. 운영용이 아니다.

| 자리 | stub이 하는 일 | 하지 않는 일 |
|---|---|---|
| C09 수집 (hub-services 모드에서 꺼짐) | `iiot.raw.*`·`iiot.device.birth.*`를 읽어 alias를 이름으로 풀고 `iiot.std.{site}`에 StdRecord(JSON)를 쓴다. 바인딩 없는 것은 `iiot.unmapped.{site}`(헤더 `unmappedMetrics` = 미매핑 메트릭 이름 목록, 허브 C09와 같다), 풀 수 없는 것은 `iiot.dlq.{site}`. DBIRTH의 값 없는 메트릭은 값으로 내지 않는다 | 미매핑 재처리, `iiot.registry.change` (→ hub-services `c09-ingest`) |
| C13 레지스트리 | 정적 파일 [config/bindings.yaml](config/bindings.yaml) | DB, 변경 이벤트 |
| C14 싱크 (hub-services 모드에서 꺼짐) | 자산·메트릭별 최신값을 메모리에 둔다 | 시계열 DB (→ hub-services `c14-sink`) |
| C16 → C17 UNS | UNS 경로별 현재값을 메모리에 두고 REST로 보여준다 | MQTT 브로커, `iiot.uns.state` |
| C18 → C19 AAS | Shell `urn:hhi:aas:{assetId}` / Submodel `OperationalData` / Property | AAS 표준 API 전체, 이력 |

## hub-services 와 같이 쓰기 (v2.2 부터, INTERFACES-v2.2 §6)

C09·C13·C14 는 이제 `l4-it/hub-services` 의 실제 서비스가 맡는다. 이 stub 은 **C16(UNS)·C18(AAS) 자리**로 남는다.

| 설정 (환경변수) | 기본 | 뜻 |
|---|---|---|
| `STUB_HUB_SERVICES` | `false` | `true` 면 stub 의 C09(`IngestStub`)를 돌리지 않고, C14 자리(`/api/std/latest`, 화면의 최신값 표)를 비운다. iiot.std 를 읽어 UNS·AAS 만 만든다 |
| `STUB_C13_URL` | (비움) | `STUB_HUB_SERVICES=true` 일 때 UNS 경로·AAS 참조를 C13 `GET /api/bindings/export` 에서 30초마다 읽는다 (예 `http://c13-registry:8080`). 비우면 정적 `config/bindings.yaml` |

- `iiot.std.{site}` 값은 헤더 `contentType` 이 `application/x-protobuf;type=hd.iiot.std.v1.StdRecord` 이면 Protobuf `StdRecord`(허브 C09), 없으면 1차 JSON `StdRecord`(stub C09)로 읽는다. `/api/overview` 의 `stdProtobuf`·`stdJson` 이 각각의 건수다.
- `is_historical=true` 값은 현재값(최신값 표·UNS·AAS)에 넣지 않는다. 그 키의 **첫 값이어도** 넣지 않는다 — 실시간 값이 올 때까지 현재값은 비어 있다 (B02).
- `STUB_HUB_SERVICES=false`(기본)면 1차와 똑같이 stub 이 C09·C14 자리까지 돈다. 두 C09 를 같이 돌리면 `iiot.std` 에 같은 값이 두 형식으로 두 번 들어가고 `iiot.unmapped`·`iiot.dlq` 도 두 배가 되므로(Kafka 콘솔의 미매핑 비율 경보가 200% 로 나온다) hub-services 를 쓸 때는 반드시 `true` 로 한다.

```bash
STUB_HUB_SERVICES=true STUB_C13_URL=http://c13-registry:8080 flock /tmp/iiot-docker.lock docker compose -f l4-it/hub-stubs/deploy/compose.yaml up -d --build
```

- Kafka 주체는 `c09-ingest` (인증서 `shared/dev-pki/out/kafka-clients/c09-ingest`), 컨슈머 그룹은 `c09-ingest-stub`, `c16-uns-stub`.
- 화면: http://localhost:3003 (2초마다 갱신). API: `/api/overview`, `/api/std/latest`, `/api/uns`, `/api/aas/shells`, `/api/aas/shells/{id}/submodels/OperationalData`.

## 실행

Kafka(스펙 05)가 떠 있는 상태에서. compose 는 Kafka 영역의 외부 네트워크 `iiot-it` 에 붙는다 (기본값. 다른 이름이면 `IT_NETWORK=…`):

```bash
flock /tmp/iiot-docker.lock docker compose -f l4-it/hub-stubs/deploy/compose.yaml up -d --build
```

## 테스트

```bash
flock /tmp/iiot-docker.lock docker build -f build-support/docker/java.Dockerfile --target test --build-arg SPEC_DIR=l4-it/hub-stubs --build-arg MODULE=hub-stub .
```

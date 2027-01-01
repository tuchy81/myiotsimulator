# 사이트 브로커 운영 매뉴얼 (DMZ 사이트 스택)

현장 사이트(DMZ)의 사이트 브로커와 그 주변 구성요소(브리지, 인증서 등록 프록시, 예외 어댑터, 레지스트리 미러, 사이트 콘솔)를 운영하는 사람을 위한 매뉴얼이다. 읽는 사람은 **사이트 운영자(operator)** 와 **사이트 관리자(admin)** 이고, 화면을 보기만 하는 **조회자(viewer)** 에게 필요한 내용도 함께 적었다.

- 기준: `l35-dmz/spec04-site-stack/README.md`와 코드(콘솔 API·화면, `install/iiot-site`, `install/templates/*.tmpl`), 아키텍처 `docs/specs-v2.3/iiot-platform-architecture.md` §5.3·§7·§11.
- 화면은 모두 2026-12-31에 개발 스택(사이트 `HHI-D01-P03`)에서 실제로 찍었다. 엣지는 `WELD-EDGE-012`(등록됨, 실행을 멈춰 오프라인)와 `WELD-EDGE-013`(온라인, 수집 드라이버 opcua·demo, 명령 링크 opcua)이다. 등록·폐기처럼 상태를 바꾸는 조작은 일회용 엣지 `DOC-EDGE-901`(화면)과 `DOC-EDGE-902`(명령)로 보여 주고 지웠다.
- 스크린샷을 다시 만드는 방법: `node docs/manuals/capture/capture-site.js [screens|flow|cli|emqx|all]`.
- 개발 환경의 주소와 계정은 이 문서에 그대로 적었다. 운영 설치(`--dev` 없음)는 개발 비밀값·개발 계정을 거부하고 EMQX 대시보드(18083)와 bridge 리스너(8884)를 호스트에 게시하지 않는다 (11.1). 사내 SSO(Keycloak OIDC) 전환은 남은 일이다.
- 2026-12-31 점검 뒤 바뀐 것: 접속 금지 해제 규칙(5.3), 운영 설치 거부 규칙(11.1), 예외 소스 `중지`가 접속까지 끊는 것(D9), 로그아웃·CSV 올리기 감사 기록. 화면은 그 전에 찍은 것이다.

## 목차

1. 사이트 스택 한눈에 보기
2. 로그인과 역할
3. 화면별 안내 (D1–D11)
4. 엣지 온보딩 (등록 → 설정 → 꾸러미 → 등록 완료)
5. 인증서: 발급·갱신·폐기·재발급·접속 금지
6. 브로커 운영 (리스너, ACL, 설정 어긋남, EMQX 대시보드)
7. 브리지 운영 (STATE, data/ack, 백필, 이중화)
8. 배포와 레지스트리 미러
9. 예외 소스 (ext)
10. 경보와 감사 기록
11. `iiot-site` 명령
12. 문제 해결
13. 부록: 중요한 콘솔 API

---

## 1. 사이트 스택 한눈에 보기

사이트 스택은 공장 하나(사이트)마다 DMZ에 한 벌 설치한다. 엣지 PC는 OT망에서 사이트 브로커로 **나가는** 연결만 하고, 브리지가 사업부 Kafka로 **나가는** 연결만 한다. IT → OT로 들어오는 포트는 없다 (아키텍처 §11.1).

```
엣지 C03 (OT망)    --8883 mTLS-->   C06 사이트 브로커 (EMQX)
엣지 C15 (OT망)    --8443 EST--->   C20 인증서 등록 프록시
엣지 C15 (OT망)    --5000/443--->   레지스트리 미러 (harbor.p03.local)
일반 MQTT 장치     --8885 TLS--->   C06 ext 리스너 --> C08 예외 어댑터 --> C06 (가상 엣지 EXT-…)
C07 브리지         --8884 mTLS-->   C06 사이트 브로커
C07 브리지         --9093 mTLS-->   사업부 Kafka
사이트 콘솔 (3001) --18083 API-->   C06,  --8081-->  C07,  DB(PostgreSQL),  미러
```

| 구성요소 | 하는 일 | 개발 스택의 컨테이너·포트 |
|---|---|---|
| C06 사이트 브로커 | EMQX 5.8.3. 리스너 3개(edge 8883, bridge 8884, ext 8885), ACL, 한도 | `iiot-site-site-broker-1`, 8883–8885, 관리 18083 |
| C07 사이트 브리지 | Sparkplug → Kafka 상향, 명령·섀도 하향, STATE(Primary Host), data/ack, 백필 허가 | `iiot-site-bridge-1` (관리 API 8081, 호스트에 안 열림) |
| C20 인증서 등록 프록시 | EST `simpleenroll`(1회용 토큰), `simplereenroll`(mTLS 갱신), 갱신 횟수 제한 | `iiot-site-est-proxy-1`, 8443 |
| C08 예외 어댑터 | ext 리스너의 일반 MQTT 데이터를 가상 엣지 `EXT-…`의 Sparkplug로 바꿈 | 프로파일 `ext` (이 스택은 `ext.enabled: false`라 없음) |
| 레지스트리 미러 | 엣지 설정 아티팩트, 공통 번들, 수집 드라이버·명령 링크 팩. 운영은 Harbor | `iiot-site-registry-1` (`registry:2`), 5000 |
| 사이트 콘솔 | 화면 D1–D11, 간이 레지스트리(엣지 등록·토큰·설정 게시), 감사 기록 | 화면 `console-ui` 3001, `console-api`, `postgres` |

알아 둘 원칙 세 가지.

1. **브로커 설정의 원본은 `site.yaml`이다.** 리스너·zone·ACL·한도는 `install/templates/*.tmpl`에 `site.yaml` 값을 채워서 만든다. 콘솔은 5분마다 실제 브로커와 비교해 차이를 "설정 어긋남"으로 알린다.
2. **엣지 정보를 바꾸는 곳은 사이트 콘솔이다.** 콘솔이 엣지 설정을 서명해 미러에 게시하고, 엣지(C15)가 가져간다. 브로커는 이 경로에 관여하지 않는다 (§5.3).
3. **콘솔은 메시지를 발행하지 않는다.** 콘솔의 MQTT 계정은 구독 3개만 허용되고, 명령은 서명 경로(C10 → C04)로만 내려간다.

## 2. 로그인과 역할

주소 http://localhost:3001 (개발). 오른쪽 위에 계정과 역할(조회자·운영자·관리자)이 보인다.

![로그인](img/site/login.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 로그인</div>

| 개발 계정 | 역할 | 한 줄 설명 |
|---|---|---|
| `viewer/viewer` | 조회자 (viewer) | 모든 화면을 보지만 아무것도 바꾸지 못한다. 바꾸는 버튼은 흐리게 꺼져 있다 |
| `operator/operator` | 운영자 (operator) | 엣지 등록·설정·게시·꾸러미·폐기·재발급, Rebirth·접속 끊기·흐름 추적, 인증서 폐기, 경보 확인 |
| `admin/admin` | 관리자 (admin) | operator의 모든 것 + 마법사, 브로커 설정·한도·되돌리기, retained 삭제, 세션 큐 비우기, 브리지 전환, 예외 소스, 엣지 삭제 |

역할별로 할 수 있는 조작 (화면에서 확인한 버튼 기준)

| 화면 | viewer | operator | admin |
|---|---|---|---|
| D1 설치 점검 | 보기 | 보기 | 사전·사후 점검, 마법사 전체 실행·단계 재실행, Kafka 접속 패키지 등록 |
| D2 대시보드 | 보기 | 보기 | 보기 |
| D3 엣지 | 보기 (흐름 추적 결과 보기) | Rebirth, 접속 끊기, 흐름 추적 시작·중지 | 같음 |
| D4 엣지 온보딩 | 목록·설정·이력 보기 | 등록·수정, 등록 코드, 등록 꾸러미, 토큰만, 재발급, 폐기, 설정 편집·검증·저장·게시·CSV·2.0 변환, 등록 정보 내보내기 | + **삭제** |
| D5 브로커 | 보기, `지금 검사` | 보기, `지금 검사` | 설정 재적용, 한도 변경, 되돌리기, retained 삭제, 세션 큐 비우기 |
| D6 브리지 | 보기 | 보기 | 액티브 전환 |
| D7 인증서 | 보기 | 인증서 폐기, 토큰 무효화 | 같음 |
| D8 배포 | 보기 | 복제 재시도 | 같음 |
| D9 예외 소스 | 보기 | 보기 | 소스 등록·편집·중지·삭제 |
| D10 경보·감사 | 보기 | 경보 확인 처리 | 같음 |
| D11 팩 카탈로그 | 보기 | 보기 | 보기 (팩 게시는 플랫폼 조직 CI) |
| `iiot-site edge …` | `list`·`show`·카탈로그 | 등록·설정·게시·꾸러미·폐기·재발급 | + `remove` |

- 권한이 없는 요청은 403이고, 거부된 시도도 감사 기록에 `실패`로 남는다.
- `/api/**`의 GET이 아닌 요청과 로그인·로그아웃은 감사 기록에 남는다 (CSV 올리기 포함). 남지 않는 것은 상태를 바꾸지 않는 설정 `검증`(`…/config/validate`)뿐이다.

같은 D4 화면을 역할별로 보면 버튼의 차이가 바로 보인다.

![D4 — viewer: 바꾸는 버튼이 모두 꺼져 있다 ("설정 편집"·"이력"은 보기용으로 열린다)](img/site/D4-viewer.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D4 — viewer: 바꾸는 버튼이 모두 꺼져 있다 ("설정 편집"·"이력"은 보기용으로 열린다)</div>

![D4 — operator: "삭제"만 꺼져 있다](img/site/D4-operator.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D4 — operator: "삭제"만 꺼져 있다</div>

![D4 — admin: 모든 버튼이 켜져 있다](img/site/D4-admin.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D4 — admin: 모든 버튼이 켜져 있다</div>

## 3. 화면별 안내 (D1–D11)

### D1 설치 점검 (admin이 조작)

![D1 설치 점검](img/site/D1-install.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D1 설치 점검</div>

- **초기 설정 마법사 6단계**: 사전 점검 → 브로커 적용 → Kafka 연결 → PKI 연결 → Harbor 미러 → 사후 점검. `전체 실행(실패 단계부터)`, 단계별 `재실행`. 단계마다 결과와 원인이 DB에 남는다.
  - 사후 점검은 콘솔 안의 시험 엣지 `CHECK-EDGE-999`가 등록 → 토큰 → EST 발급 → 8883 접속 → STATE 확인 → BIRTH·DATA → 브리지의 Kafka 적재 확인까지 한다.
  - 위 화면의 스택은 통합 설치 스크립트로 올려 마법사를 돌리지 않아 모든 단계가 `대기`로 보인다. 이 상태에서도 스택은 정상 동작한다.
- **3단계 Kafka 접속 패키지**: Kafka 콘솔이 내보낸 JSON을 올린다. 사이트·부트스트랩·주체·인증·계약 버전·쓰기/읽기 토픽이 보인다. 계약 버전은 주 버전이 같아야 받는다 (계약 1.x 패키지 `contractVer: 1.0`은 "호환 안 됨" → Kafka 콘솔에서 2.0으로 다시 받는다).
- **구성요소 버전**과 **브로커 라이선스 만료일** (개발의 오픈소스 EMQX는 "해당 없음"). 사이트 스택 구성요소(브리지, C20, C08, 콘솔)의 버전은 각 이미지의 빌드 정보에서 읽는다: 지금은 `2.0.0`, 빌드 정보가 없는 옛 이미지는 `-`. (화면에 찍힌 `1.1.0`은 고치기 전의 고정 문자열이다.)

> 운영 중인 스택에서 `전체 실행`이나 `브로커 적용`을 누르면 브로커 설정을 다시 적용한다. 설치 직후나 장애 복구 때만 쓴다.

### D2 대시보드

![D2 대시보드 (viewer)](img/site/D2-dashboard.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D2 대시보드 (viewer)</div>

가장 먼저 여는 화면이다. 온라인/등록 엣지 수, 초당 메시지, 브리지 STATE, Kafka 연결·지연, 구성요소 상태(C06·C07·C20·C08·미러·DB·콘솔), 열린 경보.

- **STATE 온라인**이 아니면 엣지는 보내기를 멈추고 자기 저널에 쌓는다. 데이터가 사라진 것은 아니다.
- C08이 `UNKNOWN (ext.enabled=false)`인 것은 예외 어댑터를 설치하지 않은 사이트의 정상 표시다.
- 위 화면의 열린 경보 2건(`BRIDGE_DOWN`, `STATE_OFFLINE`)은 스택을 다시 올리던 때 생긴 것이다. 경보는 원인이 사라져도 스스로 닫히지 않으므로 operator가 D10에서 확인 처리한다.

### D3 엣지

![D3 엣지 목록 (operator)](img/site/D3-edges.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D3 엣지 목록 (operator)</div>

| 열 | 뜻 |
|---|---|
| 온라인 | 브로커에 붙어 있고 BIRTH를 받은 상태 |
| 마지막 BIRTH | 엣지가 메트릭 정의를 보낸 마지막 시각 |
| seq 오류 | Sparkplug 순번이 건너뛴 횟수. 늘면 유실 단서. 브리지가 자동으로 Rebirth를 요청한다(엣지별 60초에 1번) |
| 저널 상태 | `LIVE` 정상, `HOLD` 쌓는 중(STATE offline 등), `REPLAY` 밀린 분량 재전송 |
| 인증서 잔여 | 30일 미만이면 빨강. 엣지는 만료 30일 전에 스스로 갱신한다 |
| 배포 리비전 | 엣지가 적용한 공통 번들 다이제스트 |

operator의 조작: `Rebirth`(메트릭 정의 다시 받기, 데이터는 끊기지 않음), `접속 끊기`(엣지는 곧 다시 붙고 그 사이 값은 저널에 쌓임). viewer에게는 둘 다 꺼져 있다.

![D3 — viewer](img/site/D3-viewer.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D3 — viewer</div>

#### 엣지 상세와 메시지 흐름 추적

엣지 이름을 누르면 상세 서랍이 열린다. 등록·인증서·게시 설정, 헬스 추세(CPU·메모리·디스크·버퍼), **최근 메시지 흐름**, 장치, 헬스 지표, 수명주기 이력, 인증서 목록.

![엣지 상세 — WELD-EDGE-013, 흐름 추적 중](img/site/D3-detail-trace.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 엣지 상세 — WELD-EDGE-013, 흐름 추적 중</div>

- `추적 시작`(operator)을 누르면 브리지가 그 엣지의 최근 200건 **머리 정보만** 모은다: 수신 시각, 타입, 장치, seq, 크기, 재전송 여부, Kafka 결과(`기록됨`·`대기`·`버려짐`·`보낼 것 없음`·`중계 안 함`)와 지연. 메트릭 이름·값과 명령 봉투 내용은 모으지 않는다.
- 30분 뒤 자동으로 꺼지고 모은 것도 버린다. 동시에 5대까지(6번째는 거부). 다 봤으면 `추적 중지`로 자리를 비운다.
- 읽는 법: 목록이 비어 있음 → 메시지가 브로커·브리지까지 오지 않음(엣지·네트워크·ACL). `Kafka` 열이 `대기`·`버려짐` → 브리지 → Kafka 구간 문제(D6). 둘 다 정상 → Kafka 콘솔의 키 흐름 추적으로 이어서 본다.
- viewer는 추적 결과를 볼 수 있지만 켜고 끌 수 없다.

### D4 엣지 온보딩

엣지 등록과 엣지 설정의 중심 화면이다. 자세한 절차는 4장.

| 열 | 뜻 |
|---|---|
| 등록 상태 | `REGISTERED`(등록만), `ENROLLED`(인증서 발급됨), `DISABLED` |
| 등록 대기 | `PENDING`(꾸러미·토큰 발급 뒤 아직 안 씀, 만료 시각 표시), `EXPIRING`(4시간 안에 만료), `USED`(사용 시각 표시), `EXPIRED`, `REVOKED`. 빨간 `접속 금지`는 폐기 뒤 새 인증서가 아직 없는 엣지 |
| 설정 | `유효`/`오류`와 저장 시각. **저장할 때의 검증 결과**다. 그 뒤 미러에 팩이 올라와도 저절로 바뀌지 않는다 (아래 주의) |
| 게시 | 게시된 다이제스트와 시각. 저장이 게시보다 나중이면 `게시 후 변경` |
| 동작 | 등록 코드, 등록 꾸러미, 토큰만, 재발급, 폐기, 설정 편집, 이력, 수정, 삭제(admin) |

> 주의: 위 화면의 `WELD-EDGE-012`는 `오류`로 보이지만, 지금 다시 `검증`하면 통과한다. 저장하던 때 미러에 opcua 2.0 팩이 없었기 때문이다. `설정` 열이 의심스러우면 설정 편집에서 `검증`을 눌러 현재 카탈로그로 다시 확인한다.

### D5 브로커

![D5 브로커 (admin)](img/site/D5-broker.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D5 브로커 (admin)</div>

위에서부터: **설정 어긋남**(원본 `site.yaml` ↔ 브로커, `지금 검사`·`모두 원본대로`), **버전·라이선스**, **지표**(접속·세션·발행률·드롭·브리지 세션 큐·인증 실패·ACL 거부), **리스너**, **클라이언트**(세션 큐·드롭·구독·속성 `edge=`·`grp=`, 브리지·어댑터 세션에만 `세션 큐 비우기`), **retained 메시지**(STATE·shadow 범위만), **최근 ACL 거부**, **한도 변경**, **원본 ACL**. 자세한 운영은 6장.

viewer·operator에게는 `지금 검사`만 켜져 있다.

![D5 — viewer: 변경 버튼이 꺼져 있다](img/site/D5-viewer.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D5 — viewer: 변경 버튼이 꺼져 있다</div>

### D6 브리지

![D6 브리지 (admin)](img/site/D6-bridge.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D6 브리지 (admin)</div>

- **상태**: 브리지 ID, 역할(`active`·`standby`), 단계, STATE와 시각, MQTT(8884)·Kafka 연결, Kafka 인증, 지연, 대기 큐, 전송/드롭, 처리율.
- **경로**: 종류별 MQTT 입력 → Kafka 출력, 누계·최근 1분·실패. 실패가 0이 아니면 빨강.
- **다운링크(명령)**: 컨슈머 그룹 `bridge-{site}`, 발행, 타 사이트 폐기, 오류.
- **Rebirth 이력**.
- `액티브 전환`(admin)은 이중화(`bridge.instances: 2`)에서만 의미가 있다. 이 스택처럼 하나만 있으면 거부된다(409). 운영 중에 시험 삼아 누르지 않는다.
- data/ack·백필·HA 상세는 이 화면에 아직 나오지 않는다. 7장의 API·지표로 본다.

### D7 인증서

![D7 인증서 — 유효 인증서 탭 (operator)](img/site/D7-certs.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D7 인증서 — 유효 인증서 탭 (operator)</div>

탭 4개: **유효 인증서**, **만료 임박**(30일 이내), **발급·갱신 이력**, **토큰**. operator는 인증서 한 장 `폐기`(사유 필수)와 미사용 토큰 `무효화`를 한다.

- "유효 인증서" 탭에는 폐기된 인증서도 `REVOKED`로 함께 보인다(탭 이름과 다르다). 상태 열로 구분한다.

![D7 — 발급·갱신 이력](img/site/D7-events.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D7 — 발급·갱신 이력</div>

![D7 — 토큰](img/site/D7-tokens.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D7 — 토큰</div>

이력의 동작: `발급`(enroll), `갱신`(reenroll), `replace`(갱신으로 대체된 이전 인증서), `폐기`. 실패 사유와 HTTP 코드(401·403·409·429)는 5장의 표로 읽는다.

### D8 배포

![D8 배포 (operator)](img/site/D8-deploy.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D8 배포 (operator)</div>

미러 상태와 상위 저장소, 링 태그(`ring-5`·`ring-25`·`ring-100`·`ring-cmd`) → 다이제스트·서명, 게시된 엣지 설정 아티팩트, 엣지별 적용 리비전(deployRev·configRev). 8장 참고.

### D9 예외 소스 (admin)

![D9 예외 소스 (admin, ext 미설치)](img/site/D9-ext.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D9 예외 소스 (admin, ext 미설치)</div>

엣지를 둘 수 없는 일반 MQTT 장치를 예외 승인 아래 받을 때 쓴다. 이 사이트는 `ext.enabled: false`라 어댑터가 없다. 9장 참고.

### D10 경보·감사

![D10 경보 (admin)](img/site/D10-alerts.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D10 경보 (admin)</div>

![D10 감사 기록](img/site/D10-audit.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D10 감사 기록</div>

10장 참고.

### D11 팩 카탈로그

미러에 올라온 **수집 드라이버**(`iiot/edge-driver/*`, 장치를 읽음)와 **명령 링크**(`iiot/edge-cmdlink/*`, PLC 명령 영역에 씀) 팩을 탭으로 보여 준다. 조회 전용이다. 팩 게시는 플랫폼 조직 CI가 `bundlectl push-driver`·`push-cmdlink`로 한다.

![D11 — 수집 드라이버 탭](img/site/D11-drivers.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D11 — 수집 드라이버 탭</div>

- 위 카드: 미러 주소·연결, 드라이버 서명 공개키(`driver-sign-2027`), 조회 시각. `미러 다시 읽기`는 30초 캐시를 건너뛴다.
- 버전 태그 색: **초록** = 서명·검사 통과 + 스키마 있음(게시에 쓸 수 있음), **노랑** = 통과했지만 스키마 없음(이 버전을 쓰는 설정은 게시 거부), **빨강** = 쓸 수 없음(번들 키 서명·무서명, 매니페스트 오류, 명령 링크 리뷰 2인 미만, 종류 불일치).
- 위 화면에서 lora·modbus·opcua `1.0.0`이 빨강인 것은 계약 1.x 팩(`apiVersion must be iiot/v2`, `spiVersion 1 not supported`)이기 때문이다. ring-25는 모두 `2.0.0`을 가리킨다.
- **종류 불일치**: 드라이버 저장소에 명령 링크를 올렸거나 그 반대인 팩은 `무효`로 보이고 쓰지 않는다.

`상세`를 누르면 버전별 매니페스트, 서명, 종류, 검수 번호·리뷰 인원, 자원, egress, **커넥터 스키마 표**, `driver.yaml`/`cmdlink.yaml`, 쓰는 엣지가 나온다.

![D11 — 수집 드라이버 opcua 상세: 스키마 표](img/site/D11-driver-detail.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D11 — 수집 드라이버 opcua 상세: 스키마 표</div>

스키마 표가 엣지 설정에 무엇을 어떻게 적을지 정한다. opcua 드라이버라면 `endpoint`는 `opc.tcp://host[:port]`, `scanIntervalMs`는 100–3,600,000, `params.security`는 `none`만, `tags[].addr`는 `ns=…;s=…` 형식이다.

![D11 — 명령 링크 탭](img/site/D11-cmdlinks.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D11 — 명령 링크 탭</div>

![D11 — 명령 링크 opcua 상세 (검수 2인, command.base 패턴)](img/site/D11-cmdlink-detail.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D11 — 명령 링크 opcua 상세 (검수 2인, command.base 패턴)</div>

쓰는 엣지 목록에 `v1 (변환 필요)`가 있으면 계약 2.0 전에 저장한 설정이라 아직 게시할 수 없다 (4.4 참고).

## 4. 엣지 온보딩

전체 흐름 (아키텍처 §5.3)

1. operator가 콘솔에서 엣지를 등록하고 엣지 설정을 써서 게시한다.
2. operator가 **등록 코드**(8자 임시 번호)를 발급해 현장 설치 담당에게 코드와 사이트 주소를 알려 준다 (4.5 절).
3. 현장에서 엣지 PC에 `sudo iiot-agent enroll --site 주소`를 실행하고 코드를 넣는다. (코드를 쓸 수 없으면 **등록 꾸러미** + `enroll --pack -`.)
4. 엣지 C15가 키를 만들어 C20에 CSR을 내고 인증서를 받는다. 설정 번들·공통 번들을 받아 검사한 뒤 기동한다.
5. D3에서 엣지가 온라인이 되고 BIRTH가 들어오는지 본다.

사람이 들고 이동하는 비밀은 꾸러미 속 1회용 토큰뿐이다 (개인키는 엣지에서 만들어 밖으로 나가지 않는다).

### 4.1 엣지 등록 (operator)

D4 `엣지 등록` → `edge_node_id`(`{부서}-EDGE-{3자리}`, 예 `WELD-EDGE-012`), 링(`ring-5`·`ring-25`·`ring-100`·`ring-cmd` 또는 직접 입력), 담당 조직, 설명.

![엣지 등록 대화상자](img/site/flow-01-register.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 엣지 등록 대화상자</div>

같은 ID가 있으면 409 (`iiot-site edge add`는 종료 1). 등록한 엣지는 `REGISTERED`, 등록 대기는 비어 있다.

### 4.2 엣지 설정 쓰기 (operator)

D4 `설정 편집`을 누르면 편집 서랍이 열린다. 저장한 적이 없으면 시작 템플릿(계약 2.0 `apiVersion: iiot/v2`)이 들어 있고 `저장 안 됨`으로 보인다.

![설정 편집 — 시작 템플릿](img/site/flow-02-config-template.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 설정 편집 — 시작 템플릿</div>

편집기의 구성

- 도구줄: `CSV 업로드`, `검증`, `저장`, `게시`, 상태 표시(`저장 안 됨`, `검증 통과`/`검증 오류`), 마지막 저장·게시.
- **수집 드라이버 (drivers)** 표: D11 카탈로그에서 고른다. 버전을 비우면 `ring 태그 따름`(엣지 ring이 가리키는 버전), 고르면 그 버전에 고정. "카탈로그" 열은 게시 검사에 쓸 버전과 `스키마 있음`/`스키마 없음`/`미러에 없음`/`ring 태그 없음`을 보여 준다.
- **명령 링크 (commandLinks)** 표: 명령을 받는 엣지만. 링크를 추가하면 `profiles`에 `cmd`가 자동으로 더해진다.
- **YAML** 탭과 **장치·태그 표** 탭. 표를 고치면 YAML의 `devices`가 다시 써진다. 장치·태그 `params`는 JSON 한 줄로 쓴다. 명령 화이트리스트(`command.whitelist`)는 YAML 탭에서만 편집한다.
- **게시 이력**.

쓰는 규칙

- 장치의 `connector`는 수집 드라이버 표의 이름(또는 `vendor`)이어야 한다.
- 태그 주소는 `addr` 한 칸. 드라이버마다 다른 값(보안 모드, 유닛 ID, 워드 수 등)은 장치·태그의 `params`에 쓴다. 키와 표기는 D11 상세의 스키마 표가 정한다.
- 명령을 받는 장치는 `command.link`(명령 링크 표의 이름), `command.base`(명령 영역 시작 주소), 필요하면 `command.params`.
- CSV 머리글: `deviceId,connector,endpoint,scanIntervalMs,tag,addr,type,engUnit` (+ 장치 params `params.{키}`, 태그 params `tagParams.{키}`). 1.x 열(`nodeId`·`address`·`words`·`field`)은 거부한다. CSV는 편집기 내용에 합쳐질 뿐 저장은 따로 한다.

![장치·태그 표 탭](img/site/flow-04-device-table.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 장치·태그 표 탭</div>

### 4.3 검증과 스키마 오류 읽기

`검증`은 계약 2.0 구조 검사 → 공통 검사(장치 ID, 태그 중복, 화이트리스트 범위, 엣지 ID·사이트 일치) → **팩 스키마 검사**(수집 드라이버는 장치, 명령 링크는 `command`)를 한다. 오류는 **장치·경로별 표**로 나온다.

![스키마 위반 설정의 검증 결과 — 8건](img/site/flow-03-validate-errors.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 스키마 위반 설정의 검증 결과 — 8건</div>

| 범위 / 경로 | 위 예의 사유 | 고치는 법 |
|---|---|---|
| `devices[PLC-07]` / `scanIntervalMs` | less than 100 | opcua 스키마 범위 100 이상 |
| `devices[PLC-07]` / `params.security` | must be one of [none] | 이 빌드는 `none`만 |
| `devices[PLC-07]` / `params.speed` | is not allowed | 스키마에 없는 키(추가 키 금지) 삭제 |
| `devices[PLC-07]` / `tags[weld/current].addr` | does not match `^(ns=[0-9]+;)?[isgb]=.+$` | `ns=3;s="DB10"."Weld"."Current"` 형식 |
| `devices[PLC-07]` / `command.base` | does not match `^ns=[0-9]+;s=.+$` | 명령 링크 스키마의 주소 형식 |
| `devices[PUMP-01]` / `-` | connector modbus is not in drivers | 수집 드라이버 표에 modbus 추가 |

그 밖에 자주 보는 사유: `not in catalog`·`미러에 팩이 없습니다`(미러에 서명된 팩 없음), `버전 x를 쓸 수 없습니다`(빨간 버전), `pack has no schema`(노란 버전), `field nodeId is not allowed in iiot/v2; use addr`(1.x 필드).

- **저장은 오류가 있어도 된다.** 다만 검증 오류가 있는 설정은 게시되지 않는다 (`검증에 실패한 설정은 게시할 수 없습니다`, HTTP 400).
- **게시는 미러를 반드시 다시 읽는다.** 미러에 닿지 않으면 게시하지 않는다. 검증·저장은 미러에 닿지 않으면 팩 쪽 검사 없이 한다(편집기에 `미러 불통 — 게시 때 다시 검사`).
- 게시하면 콘솔이 설정을 서명해 `harbor.p03.local:5000/iiot/edge-config/{엣지 소문자}:current`와 서명 태그로 올린다. 엣지는 5분 주기 동기화로 가져간다.

### 4.4 계약 1.x 설정을 2.0으로 변환

계약 2.0 전에 저장한 설정(`apiVersion: iiot/v1`)은 그대로 열리지만 게시·CSV·표 편집이 막히고, 노란 안내와 `2.0으로 변환` 버튼이 나온다.

![iiot/v1 설정 — 변환 안내](img/site/flow-05-v1-banner.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. iiot/v1 설정 — 변환 안내</div>

`2.0으로 변환`은 **미리보기**만 한다(저장 안 함). 결과 YAML, **변환 실패**(사람이 고쳐야 하는 것), 변환 결과의 검증 오류를 보여 준다.

변환 실패가 있는 예 — 한 태그에 주소 필드가 둘(`addr`·`nodeId`), 명령 링크를 정할 수 없는 connector(xgt):

![변환 미리보기 — 변환 실패 2건](img/site/flow-06-migrate-problems.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 변환 미리보기 — 변환 실패 2건</div>

변환 실패가 있으면 `변환 결과 저장`이 꺼진다. `편집기로 가져오기`로 결과를 편집기에 넣고 표시된 곳을 고친 뒤 보통 `저장`한다.

변환 실패가 없는 예:

![변환 미리보기 — 실패 없음](img/site/flow-07-migrate-ok.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 변환 미리보기 — 실패 없음</div>

`변환 결과 저장` → 확인. 게시는 따로 한다.

![변환 결과 저장 뒤 — 검증 통과](img/site/flow-08-config-saved.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 변환 결과 저장 뒤 — 검증 통과</div>

바뀌는 것: 태그 `nodeId`·`address`·`field` → `addr`, `words` → 태그 `params.words`, 장치 `security`·`host`·`port`·`unitId` 등 → 장치 `params`, `profiles`의 `conn-…` → `drivers`, `allowWrite` 삭제, 명령이 있는 opcua·modbus 장치 → `command.link`와 `commandLinks`, `command.options` → `command.params`.

### 4.5 등록 코드·등록 꾸러미 발급 (operator)

**등록 코드 (기본)**: D4 `등록 코드`. 8자 임시 번호(`K7QF-2M9P` 모양, 헷갈리는 0·O·1·I·L 없음)와 엣지에서 실행할 명령을 **한 번만** 보여 준다.

| 항목 | 내용 |
|---|---|
| 현장에 전할 것 | 코드, 사이트 주소 (창의 `sudo iiot-agent enroll --site …` 한 줄) |
| 사이트 주소 | `site.yaml`의 `edgeEndpoints.ra` 이름. `edgeEndpoints.hosts`에 그 이름이 있으면(사이트 DNS가 없는 곳) 그 IP |
| 유효기간 | 토큰과 같다 (24시간). 엣지당 유효 코드는 1개 — 새로 발급하면 이전 코드는 무효 |
| 닫히는 때 | 그 엣지에 인증서가 발급되면. 그 전에는 같은 코드로 5번까지 다시 시도할 수 있다 (사전 점검 실패 뒤 재시도) |
| 저장 | 코드 원문은 저장하지 않는다 (해시). 토큰은 엣지가 코드를 낼 때 C20이 새로 만든다 |
| 추측 방지 | C20이 출발지 주소별로 틀린 코드를 10분에 10번까지만 받는다 (넘으면 429) |
| 이력·무효화 | D4 `이력`의 "등록 코드" 표 (상태, 엣지가 낸 횟수·주소, `무효화`). 엣지 목록의 등록 대기(PENDING)에도 반영된다 |

![등록 코드 — 코드, 엣지에서 실행할 명령, 사이트 주소 (일회용 엣지의 코드다)](img/site/flow-09a-enroll-code.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 등록 코드 — 코드, 엣지에서 실행할 명령, 사이트 주소 (일회용 엣지의 코드다)</div>

![D4 이력 — 등록 코드 표 (상태, 엣지가 낸 횟수, 무효화)](img/site/flow-09b-code-history.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D4 이력 — 등록 코드 표 (상태, 엣지가 낸 횟수, 무효화)</div>

엣지에서 일어나는 일: 에이전트가 C20의 `POST /.well-known/iiot/enroll-pack`에 코드를 내고 아래 등록 꾸러미와 같은 JSON을 받아 그대로 등록한다. 그래서 주소·CA 지문·`hosts`를 사람이 옮길 필요가 없다.

**등록 꾸러미**: D4 `등록 꾸러미`. 코드를 쓸 수 없을 때(파일로 넘겨야 할 때) 쓴다. 새 1회용 토큰을 발급하고(이전 미사용 토큰은 무효) 계약 `EnrollPack` JSON을 **한 번만** 보여 준다.

![등록 꾸러미 — 토큰 값은 문서용으로 가렸다](img/site/flow-09-enroll-pack.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 등록 꾸러미 — 토큰 값은 문서용으로 가렸다</div>

| 항목 | 내용 |
|---|---|
| `edgeNodeId`, `groupId` | 엣지 ID, 사이트 |
| `registry` | 미러 주소 (`site.yaml`의 `edgeEndpoints.registry`, 개발 `harbor.p03.local:5000`) |
| `ra` | C20 주소 (`edgeEndpoints.ra`, 개발 `https://est.p03.local:8443`) |
| `raCaSha256` | C20 서버 인증서를 발급한 CA의 DER SHA-256 (엣지가 C20을 확인) |
| `token`, `expiresAt` | 1회용 토큰과 만료(24시간) |
| `hosts` | `site.yaml`의 `edgeEndpoints.hosts`가 있을 때만 (사이트 DNS가 없을 때) |

- `복사` 또는 `파일로 받기`로 현장 설치 담당에게 넘긴다. 메신저·메일 본문에 남기지 않는다. 엣지에서는 표준 입력으로 넣고(`sudo iiot-agent enroll --pack - < pack.json`), 명령 인자·환경변수로 넘기지 않는다. 등록이 끝나면 파일을 지운다.
- 아직 쓰지 않은 토큰이 있는데 다시 발급하면 확인을 묻고 이전 토큰을 무효로 만든다.
- 예전 방식처럼 토큰만 필요하면 `토큰만`.

발급 직후 D4의 등록 대기는 `PENDING`과 만료 시각이다.

![등록 대기 PENDING](img/site/flow-10-pending.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 등록 대기 PENDING</div>

### 4.6 등록 완료 확인

엣지가 꾸러미 토큰으로 인증서를 받으면 등록 대기가 `USED`(사용 시각), 등록 상태가 `ENROLLED`가 된다. D7 이력에는 `발급 … token id=N used`와 출발지 IP가 남는다.

![등록 완료 USED](img/site/flow-11-used.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 등록 완료 USED</div>

그다음 D3에서 온라인·BIRTH를 확인한다. 엣지가 오프라인이면 12장 문제 해결.

## 5. 인증서: 발급·갱신·폐기·재발급·접속 금지

### 5.1 C20의 동작

| 경로 | 인증 | 동작 |
|---|---|---|
| `GET /.well-known/est/cacerts` | — | CA 인증서 |
| `POST …/simpleenroll` | Bearer 1회용 토큰 | 신규 발급 (CN은 토큰의 엣지, OU는 사이트, SAN URI, ECDSA P-256, 365일) |
| `POST …/simplereenroll` | 기존 인증서 mTLS | 갱신. 접속 금지 중인 엣지는 거부 (403) |

| 응답 | 뜻 | 할 일 |
|---|---|---|
| 401 | 토큰 없음·만료·이미 사용·무효 (갱신은 인증서 없음) | 새 꾸러미 발급 |
| 403 | CSR CN ≠ 토큰의 엣지, 폐기된 인증서로 갱신, **접속 금지 중인 엣지의 갱신**(D7 이력에 `BANNED`), 등록 해제 | 엣지 ID 확인, `재발급` |
| 409 | 이미 유효한 인증서가 있음 (디스크 교체·재설치) | `재발급` (폐기 + 새 꾸러미) |
| 429 | 갱신이 최근 1시간에 이미 3번 성공 | `Retry-After`초 뒤 자동 회복 |
| 503 | PKI에 닿지 않음 (`Retry-After: 300`, 토큰은 소모 안 됨) | PKI 연결 확인 |

### 5.2 갱신 횟수 제한 (C20)

엣지 하나의 `simplereenroll` **성공**이 최근 1시간(구르는 창)에 3번이면 4번째는 **429 + `Retry-After`**(가장 오래된 성공이 창에서 빠질 때까지 초)이다. 횟수는 DB의 갱신 기록에서 세므로 C20을 재시작해도 이어지고, 거부된 요청은 세지 않는다. 엣지가 갱신을 반복하는 고장(시계 틀림, 저장 실패)으로 인증서를 쏟아내지 않게 막는 장치다.

아래는 일회용 엣지로 실제 확인한 것이다 (엣지 C15 대신 openssl·curl, 토큰은 꾸러미에서).

![갱신 4번째에 429 + Retry-After: 3600](img/site/cli-est-renew-limit.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 갱신 4번째에 429 + Retry-After: 3600</div>

D7 이력에는 갱신마다 `갱신 OK`와 이전 인증서의 `replace`(대체됨)가, 4번째는 `갱신 DENIED 429 simplereenroll limit 3 per hour`가 남는다. **대체는 폐기가 아니다**: 갱신 전 인증서는 만료 전까지 유효하다.

![D7 이력 — 발급, 갱신 3번과 대체, 4번째 429](img/site/flow-12-cert-events.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. D7 이력 — 발급, 갱신 3번과 대체, 4번째 429</div>

DB에는 등록마다 토큰 ID, 출발지 IP, CSR 공개키 지문(`key_fp`)도 남는다. 화면 이력에는 출발지 IP와 `token id=N used`만 보이고, 공개키 지문은 API(`GET /api/certs`의 `keyFp`)로 본다.

### 5.3 엣지 폐기, 재발급, 인증서 한 장 폐기

| 상황 | 조작 (operator) | 결과 |
|---|---|---|
| PC 도난·분실, 사용 중지 | D4 `폐기` (사유 필수) / `iiot-site edge revoke` | 그 엣지의 살아 있는 인증서 전부 폐기 + 브로커 세션 종료 + 접속 금지. **등록은 남는다** |
| 디스크 교체·재설치(같은 ID), 키 유출 의심, 409 | D4 `재발급` / `iiot-site edge reissue` | 유효 인증서 전부 폐기 → 접속 금지 → 새 꾸러미. 엣지는 그 꾸러미로 다시 `enroll` (409 없음) |
| 인증서 한 장만 문제 | D7 `폐기` | 그 인증서 폐기 + 접속 금지 (엣지 ID 단위라 그 엣지 전체가 막힌다). 다시 붙이려면 `재발급`. **도난·유출이 의심되면 이것 말고 엣지 `폐기`나 `재발급`을 쓴다** (다른 유효 인증서와 미사용 토큰까지 정리된다). 폐기 창이 "폐기하면 이 엣지의 브로커 접속이 금지되고, 금지 중에는 다른 인증서로 갱신할 수 없습니다. 다시 붙이려면 D4에서 재발급하세요"라고 알려 준다 |
| 엣지를 없앰 | D4 `삭제` (admin) / `iiot-site edge remove` | 살아 있는 인증서 폐기 + 접속 금지 뒤 등록·토큰·설정 삭제. 인증서·발급 이력은 남는다 |

폐기 사유 입력:

![폐기 — 사유 입력](img/site/flow-13-revoke-reason.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 폐기 — 사유 입력</div>

결과 알림(`폐기 N건, 접속 금지 등록, 세션 종료 …`)이 뜨고 목록에 빨간 `접속 금지`가 붙는다.

![폐기 뒤 — 접속 금지 표시](img/site/flow-14-revoked-banned.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 폐기 뒤 — 접속 금지 표시</div>

**접속 금지(ban)의 정체** (개발 대체, 운영은 CRL·OCSP 예정 B04): 모든 폐기 경로가 ① EMQX에서 세션 `edge-{엣지}`를 끊고 ② EMQX `banned`에 clientid `edge-{엣지}`와 username `{엣지}`(인증서 CN)를 올리고 ③ 콘솔 DB에 표시한다. EMQX 대시보드에서 보면 이렇다.

![EMQX 대시보드 — Banned Clients (보기만)](img/site/emqx-banned.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. EMQX 대시보드 — Banned Clients (보기만)</div>

- 접속 금지는 **재발급으로만 풀린다**: 운영자가 `재발급`으로 새 꾸러미를 내고, 엣지가 그 토큰으로 등록(`enroll`·`reenroll --pack`)해 새 인증서를 받으면 콘솔이 3초 안에 푼다. 갱신(`renew`, `simplereenroll`)으로 받은 인증서는 해제 조건이 아니다.
- 금지 중에는 그 엣지가 가진 다른 유효 인증서로도 갱신할 수 없다 (C20이 403, 이력 `BANNED`). 예전에는 다른 인증서로 갱신하면 금지가 풀렸다 (2026-12-31 점검에서 고침).
- 한계: 접속 금지는 인증서가 아니라 엣지 ID 단위다. 재발급한 새 인증서로 금지가 풀리면 폐기된 옛 인증서도 만료 전까지 다시 붙을 수 있다. EMQX가 응답하지 않아 ban 등록이 실패하면 다시 시도하지 않는다(알림에 `접속 금지 실패`).
- 엣지 단위 폐기(`폐기`·`iiot-site edge revoke`·삭제)는 **쓰지 않은 등록 토큰도 함께 무효로 한다** (응답의 `tokensRevoked`). 남겨 두면 그 꾸러미로 다시 발급받아 접속 금지가 풀리기 때문이다. 인증서 한 장만 폐기할 때(D7 `폐기`)는 토큰을 건드리지 않으므로, 필요하면 D7 `토큰` 탭에서 `무효화`한다. (이 매뉴얼을 쓰는 중에 찾아 고친 동작이다. 위 화면은 고치기 전에 찍어 등록 대기가 `PENDING`으로 남아 있다.)
- **주의: 삭제한 엣지의 EMQX ban은 남는다** (만료 없음). 같은 ID를 다시 등록해 새 인증서를 받으면 풀린다. 그 ID를 다시 쓰지 않을 것이면 그대로 둬도 해가 없다.

재발급은 확인을 한 번 묻고, 이전 인증서를 폐기했다는 안내와 함께 새 꾸러미를 보여 준다. CLI(`iiot-site edge reissue`)는 "… 브로커 세션 종료·접속 금지 (이 꾸러미로 등록해 새 인증서가 발급되면 자동 해제. 갱신으로는 풀리지 않는다)"를 출력한다.

![재발급 확인](img/site/flow-15-reissue-confirm.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 재발급 확인</div>

![재발급 — 새 꾸러미 (토큰은 가렸다)](img/site/flow-16-reissue-pack.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 재발급 — 새 꾸러미 (토큰은 가렸다)</div>

엣지 삭제는 admin만 한다 (operator에게는 버튼이 꺼져 있고, 명령은 종료 코드 3).

![삭제 확인 (admin)](img/site/flow-17-delete-confirm.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 삭제 확인 (admin)</div>

Kafka 쪽에서 폐기 엣지의 키 정리가 필요하면 Kafka 콘솔에서 따로 요청한다.

## 6. 브로커 운영

### 6.1 리스너와 한도 (C06, 아키텍처 §7.1)

| 리스너 | 포트 | 인증 | 주요 설정 | 용도 |
|---|---|---|---|---|
| `ssl:edge` | 8883 | mTLS, CN = 사용자명 | 최대 접속 10000, 접속 한도 10/s, 발행 한도 2000/s | 엣지 |
| `ssl:bridge` | 8884 | mTLS | 세션 큐 200,000, inflight 1024, 힙 512MB 강제 종료 | 브리지 |
| `ssl:ext` | 8885 | TLS + 내장 DB 계정(`ext-` 접두어) | mountpoint `ext/v1/${username}/`, 64KB, 100/s | 일반 MQTT 장치(예외) |

- 기본 리스너(tcp 1883·ssl 8883 default·ws·wss)는 모두 꺼져 있다. 전역 `max_packet_size` 256KB, 세션 만료 2h, 권한 `no_match = deny`, `deny_action = ignore`(거부된 QoS 1 발행은 PUBACK 135, 연결은 유지).
- 클라이언트 속성: edge zone에서만 `edge` = 인증서 CN, `grp` = DN의 OU. D5 클라이언트 표의 `edge=… grp=…`가 그것이다.
- 브로커는 분기점이지 저장소가 아니다. 데이터 보관은 엣지 저널과 Kafka가 한다.

![EMQX 대시보드 — Listeners (보기만)](img/site/emqx-listeners.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. EMQX 대시보드 — Listeners (보기만)</div>

![EMQX 대시보드 — Clients (보기만)](img/site/emqx-clients.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. EMQX 대시보드 — Clients (보기만)</div>

### 6.2 ACL (위에서부터 첫 일치)

| 순서 | 주체 | 규칙 |
|---|---|---|
| 1 | 전원 | `spBv1.0/+/DCMD/#` 거부 (상용 엣지 SW가 DCMD로 PLC에 직접 쓰는 것을 막는다) |
| 2 | `bridge-{site}` | 발행: STATE, `NCMD/+`, `cmd/req`, `shadow/desired`, **`iiot/v1/{site}/+/data/ack`**. 구독: `spBv1.0/{site}/#`, `cmd/ack`, `shadow/reported` |
| 3 | `site-console-{site}` | 구독만: `spBv1.0/{site}/#`, `spBv1.0/STATE/#`, `site-console/authz/deny`. 나머지 거부 |
| 4 | `ext-adapter-{site}` | 구독 `ext/v1/#`·브리지 STATE, 발행은 등록된 가상 엣지별 규칙(콘솔이 생성) |
| 5 | `ext-*` 계정 | 발행만(mountpoint로 갇힘), 구독 불가 |
| 6 | 엣지(8883) | 자기 `${grp}`·`${edge}`만. 발행: NBIRTH·NDATA·NDEATH, DBIRTH·DDATA·DDEATH, `cmd/ack`, `shadow/reported`. 구독: 브리지 STATE, NCMD, `cmd/req`, `shadow/desired`, **`data/ack`** |
| 7 | 그 외 | 거부 |

- `data/ack`(B02)는 브리지가 Kafka 적재를 확인한 엣지 메시지 범위를 엣지에 알리는 토픽이다. 엣지는 ack를 받은 저널만 지운다.
- D5 맨 아래 **원본 ACL**이 `site.yaml`·템플릿에서 만든 지금의 ACL이다. 엣지별 ACL은 편집하지 않는다(인증서 값을 쓰는 패턴 규칙이라 엣지가 늘어도 고칠 것이 없다).
- 엣지가 남의 토픽에 쓰면 D5 "최근 ACL 거부"와 경보 `ACL_DENY`로 보인다. 반복되면 그 엣지의 설정이나 인증서를 의심한다.

![EMQX 대시보드 — Authorization: 파일 소스 하나 (보기만)](img/site/emqx-authz.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. EMQX 대시보드 — Authorization: 파일 소스 하나 (보기만)</div>

### 6.3 설정 어긋남 (drift)

콘솔이 5분마다 `site.yaml`에서 기대하는 설정과 실제 브로커를 비교한다. 1건 이상이면 경보 `CONFIG_DRIFT`.

| 종류 | 예 | D5의 조작 (admin) |
|---|---|---|
| 값이 다름 (`VALUE`) | 브리지 세션 큐가 원본 200,000인데 실제 1,000 | 원본으로 되돌리기 |
| 원본에 없는 항목 (`EXTRA`) | 대시보드에서 추가한 ACL 규칙·권한 소스 | 삭제 (남기려면 `site.yaml`·템플릿에 반영한 뒤 재적용) |
| 실제에 없는 항목 (`MISSING`) | 적용이 빠진 리스너·규칙 | 재적용 |

- `지금 검사`(모든 역할)는 주기를 기다리지 않고 비교한다. `모두 원본대로`(admin)는 전부 한 번에 맞춘다.
- 비교하지 못하는 것: ext zone 값(화면에 "※ zone ext: … 비교하지 않음"), `force_shutdown`, 속성 표현식 내용, 새로 만든 zone, 인증(ext 계정), 룰 엔진, retainer, 대시보드 계정. 검사 때마다 8883·8884에 `site-console-{site}-cfgcheck-{zone}` 접속이 잠깐 생긴다.
- **어긋남 경보는 스스로 닫히지 않는다.** 되돌려 0건이 되면 D10에서 확인 처리한다. 차이가 남아 있으면 확인해도 다음 검사에서 다시 열린다.

### 6.4 한도 변경과 재적용 (admin)

- D5 `한도 변경`: 엣지 발행 한도, 엣지 접속 한도, ext 발행 한도, 브리지 세션 큐 길이. 콘솔은 **`site.yaml`을 먼저 고치고**(주석·다른 줄 유지) 그다음 달라진 값만 브로커에 적용한다. `site.yaml`을 쓸 수 없으면 502로 끝나고 브로커는 그대로다. 변경 전후 값이 감사 기록에 남는다.
- 세션 큐 길이는 새 세션부터 적용된다. 이미 붙어 있는 브리지는 예전 한도를 쓴다.
- `install/.render/emqx.conf`는 콘솔이 다시 만들지 않는다. 브로커 컨테이너를 다시 만들면 예전 값으로 떠서 어긋남으로 보인다 → `모두 원본대로` 또는 `iiot-site install`을 다시 실행.
- `설정 재적용`은 리스너·zone·ACL·한도를 통째로 다시 적용한다.

### 6.5 retained 메시지와 세션 큐 비우기 (admin)

- retained는 `spBv1.0/STATE/#`와 `iiot/v1/+/+/shadow/#` 범위만 보이고 지울 수 있다(그 밖은 400). 정상은 브리지 STATE 한 건(`{"online":true,…}`). 삭제는 사유 필수이고 지우기 전 내용이 감사 기록에 남는다. 이 사이트 브리지의 STATE를 지우면 콘솔이 브리지에 재발행을 시키고 결과를 알려 준다.
- **세션 큐 비우기**는 큐의 메시지를 잃는 조작이다(엣지는 이미 보낸 것으로 알아 다시 보내지 않는다). 큐가 잘못된 메시지로 막혀 흐름이 멈췄을 때만. 브리지·어댑터 세션에만 버튼이 있고, 사유 → 버려질 건수 확인 → 다시 확인(2분 토큰) 두 단계다. 실제로는 세션을 내보내므로 브리지가 잠깐 STATE offline이 됐다가 돌아오고, 끝나면 온라인 엣지 전체에 Rebirth를 보낸다.

### 6.6 EMQX 자체 대시보드 사용 규칙

개발 설치(`--dev`)에서만 호스트에 열린다: http://localhost:18083, 계정 `admin` / `dev-emqx-admin`(개발 전용 기본값). 운영 설치는 18083을 게시하지 않고 대시보드 비밀번호를 `secretsFile`로 받는다 (개발 기본값이면 설치 거부).

| 규칙 (운영) | 이유 |
|---|---|
| 장애 분석용으로만 쓴다. 운영망의 지정 단말에서, admin 역할자에게만 개별 계정 | 설정 변경 경로를 사이트 콘솔 하나로 둔다 |
| 대시보드로 설정을 바꾸지 않는다 | 바꾼 값은 5분 안에 어긋남 경보로 드러난다 |
| 긴급하게 직접 바꿨다면 24시간 안에 `site.yaml`에 반영하거나 되돌린다 | 그동안 어긋남 경보가 유지된다 (콘솔은 24시간을 재지 않는다) |
| 발행 도구(WebSocket Client 등)를 쓰지 않는다 | 명령은 서명 경로로만 |
| Banned Clients를 손으로 지우지 않는다 | 폐기된 엣지가 다시 붙는다. 금지 해제는 `재발급` 꾸러미로 등록했을 때만 |

## 7. 브리지 운영

### 7.1 STATE와 Kafka 장애

- 브리지는 8884에 `bridge-{site}`로 붙어 Will(offline)을 걸고, 구독한 뒤 `spBv1.0/STATE/bridge-{site}`에 `{"online":true,"timestamp":…}`(QoS 1, retain)를 낸다. 엣지는 STATE가 online일 때만 보낸다.
- Kafka produce 성공이 5초(`kafkaOfflineAfterMs`) 넘게 없으면 STATE offline, 10초 연속 성공하면 online. 실패한 레코드는 순서를 지켜 다시 보낸다(유실 없음, 중복 가능).
- seq가 끊기면 NCMD Rebirth(엣지별 60초에 1번). BIRTH 없이 온 `jid` 달린 DDATA는 Kafka로 보내지 않고 5초 기다린 뒤 Rebirth를 요청한다.

### 7.2 data/ack와 백필 (B02)

| 기능 | 동작 |
|---|---|
| data/ack | DDATA의 MQTT 5 User Property `jid`·`tier`를 Kafka 헤더로 그대로 붙이고, Kafka 적재가 성공한 jid 범위를 1초마다(또는 1,000건마다) 합쳐 `iiot/v1/{G}/{E}/data/ack`(QoS 1)로 보낸다. 조각난 jid는 모든 조각이 성공하고 1초 병합 창이 지난 뒤에만 ack. 계약 1.0 엣지(jid 없음)는 예전처럼 처리하고 ack하지 않는다 |
| 백필 허가 | 사이트 동시 10대, 엣지당 256KB/s. Kafka 발행 지연 p95 < 200ms면 1MB/s. 실시간 지연 p95 ≥ 1초면 새 허가를 멈추고 기존 허가를 256KB/s로 낮춘다 |

D6 화면에는 아직 이 블록이 없으므로 콘솔 API와 브리지 지표로 본다.

![data/ack·백필·HA — 콘솔 API와 브리지 지표](img/site/cli-bridge-status.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. data/ack·백필·HA — 콘솔 API와 브리지 지표</div>

| 값 | 정상 | 볼 때 |
|---|---|---|
| `dataAck.acksSent` / `iiot_bridge_data_ack_sent_total` | 계속 증가 | 멈추면 엣지 저널이 줄지 않는다 (`journal_unsent` 증가) |
| `dataAck.jidDiscarded`·`jidPoisoned` | 0 | BIRTH 없음·내부 큐 가득으로 버린 jid |
| `backfill.grantedEdges`, `newGrantsStopped` | 빈 목록·false (재전송 없을 때) | 재전송 중인 엣지와 허가 중단 여부 |
| `iiot_bridge_ddata_without_birth_total` | 0 근처 | 늘면 Rebirth가 잘 안 되는 엣지가 있다 |
| `ha.mode`, `iiot_bridge_leader` | `single`, 1 | 이중화면 `kafka`, 액티브 1·스탠바이 0 |

### 7.3 이중화 (선택, `bridge.instances: 2`)

- `site.yaml`의 `bridge.instances: 2` → 설치가 `BRIDGE_HA_MODE=kafka`와 프로파일 `bridge-ha`를 켜서 `bridge-b`가 뜬다. 컨슈머 그룹 `bridge-{site}-leader`로 토픽 `iiot.bridge.leader.{site}`(파티션 1)를 구독해 파티션을 받은 쪽이 액티브다. Kafka에 그 토픽과 ACL이 있어야 한다.
- 액티브만 MQTT에 붙고 STATE를 내고 하향을 소비한다. 리더를 잃으면 즉시 MQTT를 끊고, 새 액티브가 같은 Client ID와 세션으로 이어받는다. 스탠바이는 `iiot.device.birth.{site}`로 BIRTH 캐시를 미리 채운다.
- `POST /admin/failover`(D6 `액티브 전환`)는 액티브에서 202, 스탠바이·single은 409. 빠진 쪽은 15초 뒤 스탠바이로 돌아온다.
- **개발 기본값은 1이다**(메모리, 콘솔이 아직 `bridge:8081` 하나만 보는 한계). 2로 하면 `bridge`가 스탠바이일 때 D6가 스탠바이 상태를 보여 줄 수 있다. `bridge.ha.mode=k8s`는 아직 거부된다.

## 8. 배포와 레지스트리 미러

- 미러(운영 Harbor, 개발 `registry:2` `harbor.p03.local:5000`)에는 엣지 설정 `iiot/edge-config/{엣지}:current`와 서명, 공통 번들 `iiot/edge-bundle:{ring}`, 드라이버·명령 링크 팩이 있다. 엣지 C15가 여기서 가져간다(F3).
- D8의 링 태그 표에서 각 링이 가리키는 다이제스트와 서명을 확인한다. 위 화면처럼 `ring-25`만 있고 나머지가 "(미러에 없음)"이면 그 링의 엣지는 번들을 받지 못한다.
- 엣지별 적용 리비전에서 `deployRev`(번들)·`configRev`(설정)가 게시한 것과 같은지 본다. 다르면 엣지 동기화(5분)를 기다리거나 엣지 CLI로 즉시 동기화한다(사이트 콘솔에서 원격 실행하는 경로는 없다).
- `복제 재시도`(operator): 개발의 `registry:2`에는 상위 복제가 없어 미러 상태를 다시 읽기만 한다. 미러가 멈춰도 엣지는 현재 릴리스로 계속 돈다.
- 등록 꾸러미의 `registry`·`ra`·`hosts`는 `site.yaml` 최상위 `edgeEndpoints`에서 온다. 화면에서 편집하지 않는다.

## 9. 예외 소스 (ext)

- 설치 때 `site.yaml`의 `ext.enabled: true`면 C08 어댑터(프로파일 `ext`)가 뜬다. 이 사이트는 꺼져 있다.
- admin이 D9 `소스 등록`으로 ext 계정(이름은 `ext-`로 시작, 비밀번호)과 JSON 경로 → 태그·타입·단위 매핑을 만든다. 장치는 8885에 TLS + 계정으로 붙어 `ext/v1/{계정}/…`(mountpoint)에만 발행한다.
- 어댑터는 소스마다 가상 엣지 `EXT-{이름}-01`로 Sparkplug를 다시 발행하고, 콘솔이 그 가상 엣지의 ACL을 자동으로 넣는다(재적용). 수집 전용이며 이 경로로 명령을 내려보낼 수 없다.
- D9 `중지`는 그 소스의 계정을 EMQX 접속 금지(`banned`, username)로 막고 **붙어 있는 세션도 끊는다** (확인 문구: "… 계정의 접속을 막고, 붙어 있는 세션을 끊습니다. 계정과 비밀번호는 남습니다."). `다시 사용`하면 금지를 푼다. 예전에는 표시만 바꿔 이미 붙은 장치가 계속 보냈다. 비밀번호를 바꿀 때 길이가 모자라면 아무것도 바꾸지 않고 400이다.
- 예외 승인 절차(기간 한정)를 거친 장치만 등록한다 (아키텍처 §11.1 F8·F13).

## 10. 경보와 감사 기록

| 경보 | 조건 | 먼저 볼 곳 |
|---|---|---|
| `STATE_OFFLINE` | 브리지 STATE offline | D6 Kafka·MQTT 연결 |
| `BRIDGE_DOWN` | 브리지 관리 API에 닿지 않음 | `iiot-site status`, 브리지 로그 |
| `BRIDGE_QUEUE`, `QUEUE_DROP` | 브리지 세션 큐 50% 초과 / 큐 드롭 발생 (받는 속도보다 들어오는 양이 많음) | D5 지표, D6 처리율 |
| `AUTH_FAILURE` | 인증 실패 분당 10회 초과 (잘못된 인증서·계정의 반복 접속) | D5 클라이언트, D7 |
| `RATE_LIMIT` | 발행률 한도 도달 | D5 한도, 어느 엣지가 넘는지 |
| `ACL_DENY` | 엣지가 허용되지 않은 토픽에 발행·구독 | D5 최근 ACL 거부 |
| `CERT_EXPIRING` | 인증서 만료 30일 이내 (자동 갱신이 안 되고 있음) | D7 만료 임박, 엣지 시계·C20 |
| `CONFIG_DRIFT` | 원본과 브로커 설정이 다름 | D5 설정 어긋남 |
| `LICENSE_EXPIRY`, `CONN_LIMIT` | 라이선스 만료 30일 전, 접속 수 80% 초과 (Enterprise) | D5 버전·라이선스 |

- operator는 원인을 처리한 뒤 `확인 처리`한다. 설정 어긋남·큐 드롭처럼 브로커 설정을 손봐야 하는 경보는 admin에게 넘긴다.
- 감사 기록은 수행자, 역할, 동작(메서드 + 경로), 대상, 상세, 결과다. 수행자·동작(부분 일치)·건수로 거른다. 아래는 일회용 엣지의 등록부터 삭제까지가 남은 모습이다(변환 `config migrated iiot/v1 -> iiot/v2`, 꾸러미 `enroll pack issued token id=…`, 폐기, 재발급, 삭제).

![감사 기록 — DOC-EDGE-901로 거른 결과](img/site/flow-18-audit.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 감사 기록 — DOC-EDGE-901로 거른 결과</div>

- 권한 없는 시도와 로그인 전 요청(401)도 `실패`로 남는다. 감사 기록은 지우지 않는다.

## 11. `iiot-site` 명령

사이트 설치 패키지 `l35-dmz/spec04-site-stack/install/iiot-site`. 필요한 것: docker compose v2, python3.

![iiot-site 사용법](img/site/cli-usage.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. iiot-site 사용법</div>

### 11.1 설치·상태·내리기

| 명령 | 하는 일 |
|---|---|
| `./iiot-site install -f site.yaml [--dev] [--stubs] [--no-build]` | `site.yaml` → `.render/`(emqx.conf, acl.conf, api_keys, .env, conn/) 생성 후 `docker compose up -d`. `--dev`: 개발 설치(아래), `--stubs`: 스텁 Kafka·엣지 스텁(`--dev` 필요), `--no-build`: 이미지를 다시 만들지 않음 |
| `./iiot-site render -f site.yaml [--dev]` | 설정만 만든다. **`.render/`를 덮어쓰므로** 운영 중인 스택에서 시험 삼아 돌리지 않는다 |
| `./iiot-site status` / `logs [서비스]` | `docker compose ps` / 로그 200줄 |
| `./iiot-site down [-v]` | 내리기 (`-v`는 볼륨까지 삭제: 콘솔 DB가 사라진다) |
| `./iiot-site compose …` | 같은 프로젝트로 docker compose 직접 호출 |

- 호스트 포트는 `HOST_PORT_EDGE`·`_EXT`·`_EST`·`_REGISTRY`·`_CONSOLE`(+ 개발 설치에서 `_BRIDGE`·`_DASHBOARD`), 네트워크 대역은 `IIOT_SITE_SUBNET`, 인증서 디렉터리는 `IIOT_PKI_DIR`.

**개발 설치와 운영 설치** (`--dev`가 있고 없고)

| 항목 | `--dev` (개발) | `--dev` 없음 (운영) |
|---|---|---|
| `ra.mode: dev` (내장 개발 CA) | 허용 | 거부 |
| 비밀값 (EMQX 대시보드 비밀번호·API 비밀, DB 비밀번호, 콘솔·브리지 내부 토큰) | 개발 기본값 | `site.yaml`의 `secretsFile`(권한 0600, `KEY=VALUE`) 또는 환경변수 `EMQX_DASHBOARD_PASSWORD`·`EMQX_API_SECRET`·`CONSOLE_DB_PASSWORD`·`CONSOLE_INTERNAL_TOKEN`·`BRIDGE_ADMIN_TOKEN`. 없거나 개발 기본값과 같으면 거부 |
| 콘솔 사용자 | `admin/admin`, `operator/operator`, `viewer/viewer` | `secretsFile`에 `CONSOLE_USERS=이름:{bcrypt}해시:역할[,…]`로 준다 (환경변수로는 받지 않는다). 평문 비밀번호·개발 계정·모르는 역할·admin 없음은 거부 (사내 SSO 전환 전까지) |
| `--stubs` | 허용 | 거부 |
| 개발 CA 키 `ca.key` | C20에 붙인다 | 붙이지 않는다 |
| EMQX 대시보드 18083, bridge 리스너 8884 | 호스트에 게시 | 게시하지 않는다 (사이트 스택 안에서만) |

- 운영 설치가 거부되면 **사유를 항목별로 출력하고 종료 코드 2**로 끝난다. 아무것도 만들거나 띄우지 않는다. 사유를 모두 고친 뒤 다시 실행한다.
- `secretsFile`은 권한이 0600이어야 한다 (더 넓으면 읽지 않고 거부). 비밀값은 8–128자의 공백·따옴표·역슬래시 없는 ASCII 글자다.
- 콘솔 API도 한 번 더 본다: 개발 설치가 아닌데 평문 비밀번호 사용자가 있거나 비밀번호가 개발 계정 값이면 기동하지 않는다.

```
# secrets.env (chmod 600). site.yaml 에 secretsFile: ./secrets.env
EMQX_DASHBOARD_PASSWORD=…
EMQX_API_SECRET=…
CONSOLE_DB_PASSWORD=…
CONSOLE_INTERNAL_TOKEN=…
BRIDGE_ADMIN_TOKEN=…
CONSOLE_USERS=ops-admin:{bcrypt}$2a$10$…:admin,ops1:{bcrypt}$2a$10$…:operator
```

```
$ ./iiot-site install -f site.yaml        # --dev 없이, secretsFile 없이
[iiot-site] 운영 설치를 거부합니다 (--dev 없음). 사유 6건:
  - EMQX_DASHBOARD_PASSWORD: 값이 없습니다 — EMQX 대시보드 admin 비밀번호. site.yaml의 secretsFile(0600) 또는 환경변수로 주세요
  …
```

- 운영 설치는 규칙 시험(16건)까지만 확인했다. 운영 설치로 실제 스택을 올려 본 기록은 없다.
- 이 매뉴얼의 화면과 주소(18083 대시보드 등)는 개발 설치 기준이다. 운영 설치에서 EMQX 대시보드를 봐야 하면 사이트 스택 호스트에서 컨테이너 망으로 들어간다.
- `ext.enabled: true`면 프로파일 `ext`, `bridge.instances: 2`면 `bridge-ha`가 자동으로 켜진다.

![iiot-site status](img/site/cli-status.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. iiot-site status</div>

### 11.2 `iiot-site edge` — 화면 없이 엣지 관리

콘솔 REST(`IIOT_SITE_CONSOLE`, 기본 http://localhost:3001)를 부른다. 역할 판정과 감사 기록은 콘솔이 한다.

![iiot-site edge -h](img/site/cli-edge-help.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. iiot-site edge -h</div>

- 로그인 관련: `edge login [--user U] [--password-stdin]`(세션 쿠키 저장. 다른 명령은 필요하면 스스로 로그인한다), `edge whoami`(지금 사용자와 역할), `edge logout`.
- 인증(개발): `IIOT_SITE_USER`/`IIOT_SITE_PASSWORD`, 또는 `~/.config/iiot-site/cli.conf`(`url=`, `user=`, `password=`; 권한 600), 없으면 묻는다. 세션 쿠키 `~/.config/iiot-site/session.cookies`(600), `logout`으로 지운다.
- 종료 코드: 0 성공, 1 콘솔 오류·검증 실패, 2 사용법, 3 인증·권한 부족(필요한 역할을 알려 준다).

조회:

![edge whoami, list, show](img/site/cli-edge-list.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. edge whoami, list, show</div>

카탈로그(`edge driver list|show`, `cmdlink list|show`):

![수집 드라이버·명령 링크 카탈로그](img/site/cli-catalog.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. 수집 드라이버·명령 링크 카탈로그</div>

등록과 설정 — 스키마 위반이면 저장은 되지만 종료 1, 게시는 400:

![edge add, config put, publish](img/site/cli-onboard.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. edge add, config put, publish</div>

계약 1.x 설정 변환 — `config migrate`는 미리보기(저장 안 함, 변환 실패가 있으면 종료 1), `--apply`는 실패가 없을 때 저장(게시는 따로):

![config migrate, --apply, validate](img/site/cli-migrate.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. config migrate, --apply, validate</div>

꾸러미·폐기·삭제 — `pack -o`는 권한 600 파일, operator의 `remove`는 종료 3, admin으로 로그인해 삭제:

![edge code — 코드 발급, 엣지가 하는 교환(curl로 흉내, 토큰 가림), 등록 대기](img/site/cli-code.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. edge code — 코드 발급, 엣지가 하는 교환(curl로 흉내, 토큰 가림), 등록 대기</div>

![edge pack, list, revoke, remove](img/site/cli-pack-revoke.png)
<div style="font-size:8.5pt;color:#57606a;margin:-2pt 0 8pt 0">그림. edge pack, list, revoke, remove</div>

명령 요약

```bash
cd l35-dmz/spec04-site-stack/install
export IIOT_SITE_USER=operator IIOT_SITE_PASSWORD=operator
./iiot-site edge add WELD-EDGE-014 --ring ring-25 --org 용접
./iiot-site edge config put WELD-EDGE-014 -f edge-config.yaml
./iiot-site edge validate WELD-EDGE-014            # = edge config validate [-f FILE]
./iiot-site edge publish WELD-EDGE-014             # = edge config publish
./iiot-site edge config get WELD-EDGE-014 [-o FILE]
./iiot-site edge config migrate WELD-EDGE-014 [--apply] [-f FILE] [-o FILE]   # -f: 저장된 설정 대신 이 파일을 변환
./iiot-site edge driver list [--json] [--refresh] | show opcua [--json]   # --refresh: 30초 캐시를 버리고 미러를 다시 읽음
./iiot-site cmdlink list | show opcua [--json]     # = edge cmdlink …
./iiot-site edge code WELD-EDGE-014                # 등록 코드(8자)와 엣지에서 실행할 명령을 보여 준다
./iiot-site edge pack WELD-EDGE-014 -o pack.json   # -o 없으면 표준 출력 → iiot-agent enroll --pack -
./iiot-site edge list | show WELD-EDGE-014 [--json]
./iiot-site edge reissue WELD-EDGE-014 -o pack.json
./iiot-site edge revoke WELD-EDGE-014 --reason "PC 분실"
./iiot-site edge login --user admin [--password-stdin] && ./iiot-site edge remove WELD-EDGE-014 [--yes]
./iiot-site edge whoami; ./iiot-site edge logout
```

없는 것: `edge pack --qr`, 운영 OIDC 장치 코드 로그인.

## 12. 문제 해결

| 증상 | 확인 | 조치 |
|---|---|---|
| 엣지가 D3에 오프라인 | D4 등록 대기·`접속 금지`, D7 이력, D5 클라이언트에 `edge-{엣지}`가 있는지 | 등록 전이면 꾸러미 확인. `접속 금지`면 재발급. 인증서 있는데 안 붙으면 엣지 쪽 네트워크·시계 |
| 엣지 등록이 401 | D7 이력 `실패 사유` | 등록 코드·토큰 만료·사용됨·무효 → 새 등록 코드(또는 꾸러미) |
| 등록이 409 | 이미 유효 인증서 (디스크 교체) | `재발급` |
| 등록·갱신이 403 | CN 불일치, 폐기된 인증서, 접속 금지 중인 엣지의 갱신(이력 `BANNED`) | 엣지 ID 확인, `재발급` |
| `iiot-site install`이 종료 2 | 운영 설치 거부 (개발 비밀값·계정, `secretsFile` 없음 등) | 출력된 사유를 고친다. 개발 환경이면 `--dev` (11.1) |
| 갱신이 429 | 1시간에 3번 성공 | `Retry-After`초 기다림. 반복되면 엣지 시계·저장 문제 |
| 게시가 거부됨 | 편집기 검증 오류 표 | 4.3 표대로. `미러에 팩이 없습니다`면 D11·D8 확인 |
| `iiot/v1` 설정 게시 불가 | 노란 변환 안내 | 4.4 `2.0으로 변환` |
| D4 `설정 오류`인데 내용은 맞음 | 저장 때의 결과 | `검증`을 다시 눌러 확인 후 저장 |
| STATE offline | D6 Kafka 연결·마지막 오류, D1 3단계 패키지 | Kafka 회복 후 10초면 online. 엣지는 그동안 저널에 쌓는다 |
| 값이 Kafka에 안 들어옴 | D3 흐름 추적의 `Kafka` 열, D6 경로 실패 | 비어 있으면 엣지·ACL, `대기`·`버려짐`이면 Kafka 쪽 |
| 엣지 저널이 줄지 않음 | 7.2 `acksSent`, 엣지 헬스 `journal_unsent` | 브리지 data/ack·ACL(`data/ack` 구독) 확인 |
| 설정 어긋남 경보 | D5 차이 목록 | 원인을 확인하고 되돌리기, D10 확인 처리 |
| ACL 거부 반복 | D5 최근 ACL 거부의 clientId·토픽 | 그 엣지의 설정(그룹·엣지 ID)과 인증서 OU·CN |
| D11 미러 불통 | D8 미러 상태 | 미러 컨테이너·DNS(`harbor.p03.local`) |

## 13. 부록: 중요한 콘솔 API

모두 `/api` 아래, 세션 쿠키(`POST /api/auth/login`). OpenAPI는 `/api/openapi`, `/api/docs`.

| 메서드 | 경로 | 최소 역할 |
|---|---|---|
| POST · GET | `/auth/login`, `/auth/logout`, `/auth/me` | — |
| GET | `/overview`, `/edges`, `/edges/{e}`, `/edges/{e}/config`, `/tokens` | viewer |
| POST · PUT | `/edges`, `/edges/{e}` | operator |
| DELETE | `/edges/{e}` (인증서 폐기 + 접속 금지 뒤 삭제) | admin |
| PUT · POST | `/edges/{e}/config`, `/config/validate`, `/config/import-csv`, `/config/publish` | operator |
| POST | `/edges/{e}/config/migrate[?apply=true]` | operator |
| POST | `/edges/{e}/pack`, `/reissue`(`X-Revoked-Serials`), `/revoke {reason}` | operator |
| POST · DELETE | `/edges/{e}/tokens`, `/edges/{e}/tokens/{id}`, `/tokens/{id}` | operator |
| POST | `/edges/{e}/rebirth`, `/edges/{e}/disconnect` | operator |
| GET · POST · DELETE | `/edges/{e}/trace` (조회 viewer, 시작·중지 operator) | viewer · operator |
| GET | `/drivers[?refresh=true]`, `/drivers/{n}`, `/cmdlinks[?refresh=true]`, `/cmdlinks/{n}` | viewer |
| GET | `/registry/export` | operator |
| GET | `/broker/listeners`, `/metrics`, `/clients`, `/acl-denials`, `/config`, `/diff[?refresh=true]`, `/retained`, `/license` | viewer |
| PUT · POST | `/broker/limits`, `/broker/apply`, `/broker/diff/revert` | admin |
| DELETE · POST | `/broker/retained?topic=&reason=`, `/broker/sessions/{clientId}/purge` | admin |
| GET | `/bridge/status`(role·ha·dataAck·backfill 포함), `/bridge/events?type=` | viewer |
| POST | `/bridge/failover` | admin |
| GET · POST | `/certs`, `/certs/{serial}/revoke` | viewer · operator |
| GET · POST | `/deploy`, `/deploy/sync` | viewer · operator |
| GET · POST · PUT · DELETE | `/ext/sources`, `/ext/status`, `/ext/sources/{name}` | viewer · admin |
| GET · POST | `/alerts?open=`, `/alerts/{id}/ack` | viewer · operator |
| GET | `/audit?limit=&actor=&action=` | viewer |
| GET · POST | `/wizard`, `/kafka/package`, `/preflight/run`, `/postflight/run`, `/wizard/run`, `/wizard/steps/{step}/run` | viewer · admin |

다른 구성요소

| 구성요소 | 경로 |
|---|---|
| C20 (8443) | `GET /.well-known/est/cacerts`, `POST …/simpleenroll`, `POST …/simplereenroll` |
| 브리지 관리 (8081, `X-Admin-Token`, 호스트에 안 열림) | `GET /admin/status`, `/admin/edges[/{e}]`, `POST /admin/edges/{e}/rebirth`, `POST /admin/failover`, `GET /admin/events`, `POST·DELETE·GET /admin/edges/{e}/trace`; 지표 `GET /actuator/prometheus` |
| EMQX 관리 (18083, 콘솔 전용 API 키) | 콘솔이 쓰는 유일한 자동 사용자. 콘솔은 `/publish` 호출을 스스로 거부한다 |

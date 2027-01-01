# 운영 매뉴얼

계약 2.0 (아키텍처 v2.5, 구현 사양서 v2.4) 기준의 운영 매뉴얼이다. 세 매뉴얼 모두 완성본이다. 화면과 명령 출력은 2026-12-31에 통합 스택(`integration/up.sh`)과 엣지 쌍(`integration/edges.sh up WELD-EDGE-013`)을 올린 상태에서 찍었다.

| 매뉴얼 | 대상 | 다루는 것 | 문서 | PDF |
|---|---|---|---|---|
| 엣지 운영 매뉴얼 | 현장 설치 담당, 엣지 운영자, 플랫폼 운영자 | C15 `iiot-agent`(preflight, 등록 코드·꾸러미 등록, status, 관리 화면 `ui`, sync·renew, 드라이버·명령 링크, 명령 스위치, 인증서, 문제 해결), DinD 개발 엣지 쌍 | [edge-manual.md](edge-manual.md) | [pdf/edge-manual.pdf](pdf/edge-manual.pdf) |
| 사이트 브로커 운영 매뉴얼 | 사이트 운영자·관리자 (viewer·operator·admin) | 사이트 콘솔 D1–D11(엣지 온보딩, 스키마 검증, 2.0 변환, 등록 코드·등록 꾸러미, 인증서 폐기·재발급, 브로커, 브리지, 배포, 드라이버·명령 링크 카탈로그, 경보·감사), EMQX, `iiot-site` CLI | [site-broker-manual.md](site-broker-manual.md) | [pdf/site-broker-manual.pdf](pdf/site-broker-manual.pdf) |
| Kafka 영역 운영 매뉴얼 | Kafka·플랫폼 운영자·관리자 (viewer·operator·admin) | Kafka 콘솔 K1–K10(카탈로그, 사이트 온보딩, ACL, 컨슈머 그룹, 레코드 조회·jid, DLQ·미매핑, 스키마, 경보), 허브 서비스 C09–C14, `iiot-kafka` CLI, 유실 대조(`jid-check`) | [kafka-manual.md](kafka-manual.md) | [pdf/kafka-manual.pdf](pdf/kafka-manual.pdf) |

- 개발 환경 계정: `viewer/viewer`, `operator/operator`, `admin/admin` (운영은 사내 SSO의 역할). 각 매뉴얼에 역할별로 할 수 있는 것을 표로 적었다.
- 드라이버·명령 링크를 **만드는** 개발자는 [수집 드라이버 개발자 안내서](../guides/driver-developer-guide.md)와 [명령 링크 개발자 안내서](../guides/cmdlink-developer-guide.md)를 본다.
- 매뉴얼을 쓰며 찾은 화면·동작 결함은 아키텍처 v2.5 §15의 X28(엣지), X29(사이트 콘솔), X30(Kafka 콘솔·허브)에 있다. 그중 엣지 폐기가 미사용 등록 토큰을 남기던 것(X29 ①), C15 실패 개수가 남던 것(X28 ⑤), K8 미매핑이 "(메트릭 미상)"으로 나오던 것(X30 ①)은 고쳤다. 고치기 전에 찍힌 화면에는 본문에 "고치기 전"이라고 적었다.
- 2027-01-01에 엣지 관리 화면 `iiot-agent ui`를 새로 짰다 (에이전트·호스트·컨테이너·이벤트 구역, 키 막대, 롤백·명령 스위치·저널 화면, 한국어/English). 엣지 매뉴얼 3.2절을 새로 쓰고 그 화면(`ui-*.png`, `cli-ui-once.png`, `cli-help.png`)을 다시 찍었다. 나머지 화면은 2026-12-31 것이다.
- 2027-01-01에 **등록 코드**(8자 임시 번호로 엣지 등록)를 더했다. 엣지 매뉴얼 2.2·2.4절, 사이트 브로커 매뉴얼 4장·4.5절을 고치고 화면을 다시 찍었다: 엣지 `cli-enroll-code.png`(새로, `capture-enroll-code.py`)·`cli-help.png`·`cli-help-enroll.png`, 사이트 `flow-*.png` 전부(새 화면 `flow-09a-enroll-code.png`, `flow-09b-code-history.png`)·`D4-*.png`·`emqx-banned.png`·`cli-*.png`(새 화면 `cli-code.png`). 그 밖의 화면은 앞의 날짜 것이다.
- 2026-12-31 점검 뒤 본문을 고쳤다 (에이전트 2.1.0·번들 3.1.0의 로컬 버스 계정, 접속 금지 해제 규칙, 운영 설치 거부 규칙, 경보 코드명, CLI 옵션). 화면은 다시 찍지 않았다. 본문을 고치면 PDF를 다시 만든다 (아래).
- 증상으로 찾으려면 [문제 해결 통합 색인](../guides/troubleshooting-index.md), 용어는 [용어집](../glossary.md), 계약 1.x에서 올라올 때는 [전환 절차서](../guides/migration-1x-to-2.0.md)를 본다.

## 다시 만들기

| 작업 | 명령 (저장소 루트에서) |
|---|---|
| 도구 설치 | `cd docs/manuals/tools && npm install` (puppeteer-core + 시스템 Chromium, Noto Sans CJK KR 글꼴) |
| 엣지 캡처 | 등록 코드 등록 장면: `python3 docs/manuals/capture/capture-enroll-code.py` (일회용 쌍 `WELD-EDGE-014`를 먼저 올린다. 그 엣지를 해제·재발급하고 다시 등록한다). 나머지: `python3 docs/manuals/capture/capture-edge.py` (엣지 쌍 필요. `--no-cli`는 ui 화면만, `--only=cli-help,cli-ui-once`는 그 CLI 출력만), 브라우저 화면 `node docs/manuals/capture/capture-edge.js` |
| 사이트 캡처 | `node docs/manuals/capture/capture-site.js all` (`screens`·`flow`·`emqx`·`cli`로 나눠 돌릴 수 있다. `ONLY=D4-viewer,D4-operator,D4-admin … screens`는 그 화면만) |
| Kafka 캡처 | `node docs/manuals/capture/capture-kafka.js`, CLI·허브 `bash docs/manuals/capture/capture-kafka-cli.sh` |
| 터미널 출력 → PNG | `node docs/manuals/tools/term2png.js <출력.txt> <out.png> --title …` |
| PDF | `node docs/manuals/tools/md2pdf.js docs/manuals/edge-manual.md docs/manuals/pdf/edge-manual.pdf` (나머지 둘도 같음) |

- 시스템 Chromium이 snap이면 `/tmp` 아래 파일을 읽지 못한다. 입력·출력은 저장소 안에 둔다.
- 캡처 스크립트 일부는 상태를 바꾸는 시연(임시 엣지 `DOC-EDGE-9xx`, 임시 사이트 `HHI-D01-P99`)을 하고 지운다. 각 스크립트 머리의 주석을 먼저 읽는다.

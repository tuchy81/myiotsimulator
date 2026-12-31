# 서비스 기본 설정 (공통 배포 번들의 config/)

| 경로 | 쓰는 서비스 | 내용 |
|---|---|---|
| `driver-service.tmpl.yaml` | C15 | 수집 드라이버 팩마다 `collector-{name}` 서비스 1개 + 네트워크 1개 (R12, 읽기 전용 수집) |
| `cmd-links.tmpl.yaml` | C15 | 명령 링크 덧씌움 `render/compose.cmd.yaml` (cmd 서비스에 `/opt/iiot/cmdlinks/{name}` ro 마운트·`CMD_LINKS`만, R13. 링크가 없으면 `services: {}`) |
| `driver-denylist.yaml` | C15 | 적용하지 않을 팩 다이제스트 |
| `localbus/credentials/{c01,c03,c04,c05}` | localbus, 각 서비스 | 로컬 버스 서비스별 계정의 비밀번호 (파일 내용). `edge-internal` 안에서 서비스를 구분하는 용도다 |

로컬 버스의 리스너·ACL·큐 설정은 `iiot/mosquitto` 이미지에 들어 있다 (스펙 03 §4).
엣지마다 다른 값(브로커 주소, 프로파일, 저널 설정, 커넥터)은 엣지 설정 번들에서 C15가 `render/`로 만든다.

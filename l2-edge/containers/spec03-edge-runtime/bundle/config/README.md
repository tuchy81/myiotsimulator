# 서비스 기본 설정 (공통 배포 번들의 config/)

| 경로 | 쓰는 서비스 | 내용 |
|---|---|---|
| `driver-service.tmpl.yaml` | C15 | 수집 드라이버 팩마다 `collector-{name}` 서비스 1개 + 네트워크 1개 (R12, 읽기 전용 수집) |
| `cmd-links.tmpl.yaml` | C15 | 명령 링크 덧씌움 `render/compose.cmd.yaml` (cmd 서비스에 `/opt/iiot/cmdlinks/{name}` ro 마운트·`CMD_LINKS`만, R13. 링크가 없으면 `services: {}`) |
| `driver-denylist.yaml` | C15 | 적용하지 않을 팩 다이제스트 |

로컬 버스의 리스너·기본 ACL(c03·c04·c05)·큐 설정은 `iiot/mosquitto` 이미지에 들어 있다 (스펙 03 §4).
로컬 버스 계정의 비밀번호는 번들에 없다 (번들 3.1.0, 점검 A-02). C15 2.1.0이 엣지마다 무작위로 만들어 `/var/lib/iiot/agent/localbus/{계정}`(0600)에 보관하고,
적용 때마다 `render/localbus/credentials/{c03,c04,c05,c01-{드라이버}}`(0644)로 쓴다. 이 디렉터리에 `localbus/credentials/`를 다시 두면 CI 검사(`policy-check --dir`)가 막는다.
엣지마다 다른 값(브로커 주소, 프로파일, 저널 설정, 커넥터)은 엣지 설정 번들에서 C15가 `render/`로 만든다.

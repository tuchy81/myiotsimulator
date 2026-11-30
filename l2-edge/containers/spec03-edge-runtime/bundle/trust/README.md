# 명령 서명 공개키 (공통 배포 번들의 trust/)

CI가 조립할 때 명령 서명 공개키(`{kid}.pub`, Ed25519 SPKI PEM)를 여기에 넣는다. 현재 키와 다음 키, 최대 2개다 (스펙 00 §8.1).
C15가 `/etc/iiot/trust/`로 복사하고 C04가 읽는다. kid는 확장자를 뺀 파일 이름이다.
저장소에는 키를 두지 않는다. 개발 키는 `shared/dev-pki/out/trust/cmd-sign-2026q4.pub`이다.

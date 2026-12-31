package com.myiot.kafkatestkit;

/** 스펙 05 §7 시험 키트. 하위 명령: raw-gen, cmd-pub, catalog-check, jid-check(B02). */
public final class Main {
    private Main() {}

    public static void main(String[] argv) throws Exception {
        if (argv.length == 0) usage(2);
        int code;
        try {
            code = switch (argv[0]) {
                case "raw-gen" -> RawGenerator.run(new Args(argv, 1));
                case "cmd-pub" -> CommandPublisher.run(new Args(argv, 1));
                case "catalog-check" -> CatalogChecker.run(new Args(argv, 1));
                case "jid-check" -> JidCheck.run(new Args(argv, 1));
                case "help", "--help", "-h" -> usage(0);
                default -> usage(2);
            };
        } catch (IllegalArgumentException e) {
            System.err.println("오류: " + e.getMessage());
            code = 2;
        }
        System.exit(code);
    }

    private static int usage(int code) {
        System.err.println("""
                사용법: testkit <명령> [옵션]

                raw-gen        브리지를 흉내 내 iiot.raw.{site}, iiot.device.birth.{site}, iiot.device.lifecycle,
                               iiot.device.health 에 스펙 00 형식의 레코드를 쓴다
                  --bootstrap host:port      (기본 kafka-d01.hhi.local:9093, 환경변수 KAFKA_BOOTSTRAP)
                  --cert --key --ca          PEM 경로 (기본 /pki/bridge/client.{crt,key}, /pki/ca.crt)
                  --sites A,B                사이트 코드 (기본 HHI-D01-P03). 인증서 하나로 여러 사이트를 쓰려면 dev-test 인증서
                  --edges N --devices N --tags N   사이트당 엣지, 엣지당 장치, 장치당 태그 (기본 2, 1, 20)
                  --period-ms N              DDATA 주기 (기본 1000)
                  --health-period-s N        health 주기 (기본 10)
                  --duration-s N             실행 시간. 0 이면 멈출 때까지 (기본 30)
                  --bridge-id ID             bridgeId 헤더 (기본 bridge-{site})
                  --no-death                 끝낼 때 DDEATH·NDEATH 를 쓰지 않는다
                  --jid                      DDATA 에 B02 헤더 jid(엣지별 1부터 1씩)·tier=live 를 붙인다 (jid-check 시험용)

                cmd-pub        개발 키로 서명한 명령(JWS)을 iiot.cmd.request.{site} 에 쓴다. 개발 환경 전용 (--dev 필수)
                  --dev --site S --edge E --device D [--tag weld/current_sp] [--command-code 1201]
                  --value 245.0 --value-type Float [--unit A] [--risk L2] [--ttl-s 10]
                  --sign-key /pki/cmd-sign/cmd-sign-2026q4.key [--kid cmd-sign-2026q4]
                  --cert --key --ca          (기본 /pki/kafka-clients/dev-test/client.{crt,key})

                catalog-check  클러스터와 카탈로그의 차이를 출력한다. 차이가 있으면 종료 코드 1, 오류는 2
                  --catalog-dir DIR [--overlay acls.dev.yaml] [--area kafka-area.yaml | --rf N]
                  --sites A,B | (생략하면 catalog/sites.yaml, 그것도 없으면 iiot.raw.* 토픽에서 추정)  [--stopped-sites C]
                  --production               운영 규칙도 검사 (dev-test 없음, iiot.cmd.request.* 쓰기는 c10-command 만,
                                             kafka-console 읽기 전용, kafka-console-maint 는 스펙이 적은 권한만)
                  --offline                  클러스터 없이 카탈로그 파일의 규칙만 검사
                  --cert --key --ca          (기본 /pki/kafka-clients/kafka-console/client.{crt,key} — 읽기 전용 계정)

                jid-check      엣지 journal-inspect 가 내보낸 jid 목록과 iiot.raw.{site} 의 jid 헤더를 대조한다 (B02 유실 판정).
                               빠진 jid 가 있으면 종료 코드 1, 없으면 0 (중복은 유실이 아니다), 오류는 2
                  --site S --edge E --jids FILE|-  한 줄에 범위 목록("1001-1050,1063") 또는 첫 칸이 jid 인 CSV. '#' 주석. "-" = 표준 입력
                  [--from-ts epochMs]        이 시각 이후 레코드만 (기본: 처음부터). 시작 시점의 끝 오프셋까지 읽는다
                  [--show N]                 빠진 범위를 앞 N개까지 출력 (기본 20)
                  --cert --key --ca          (기본 /pki/kafka-clients/kafka-console/client.{crt,key} — 읽기 전용, 그룹 없이 읽음)
                """);
        return code;
    }
}

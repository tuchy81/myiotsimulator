package com.myiot.edge.testkit;

import java.util.Arrays;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 시험 키트 진입점. 첫 인자가 도구 이름이면 그 도구만 돌리고 끝낸다. 없으면 TESTKIT_MODE(site-stub | fake-plc) 서비스로 뜬다.
 *
 * <pre>
 * sign-cmd        명령 시험 서명기 (JWS를 표준 출력으로)
 * journal-inspect 저널 검사기
 * policy-check    공통 배포 번들 정책 검사 (R1–R13 + 스펙 03 §2 표 + 템플릿 2종)
 * </pre>
 */
@SpringBootApplication
public class TestkitApplication {
    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            String[] rest = Arrays.copyOfRange(args, 1, args.length);
            int code = switch (args[0]) {
                case "sign-cmd" -> CommandSigner.main(rest);
                case "journal-inspect" -> JournalInspector.main(rest);
                case "policy-check" -> PolicyCheck.main(rest);
                default -> {
                    System.err.println("unknown tool " + args[0] + " (sign-cmd | journal-inspect | policy-check)");
                    yield 2;
                }
            };
            System.exit(code);
        }
        SpringApplication.run(TestkitApplication.class, args);
    }

    /** --key value 형태의 인자. */
    static String arg(String[] args, String name, String def) {
        for (int i = 0; i < args.length - 1; i++) if (args[i].equals("--" + name)) return args[i + 1];
        return def;
    }

    static boolean flag(String[] args, String name) {
        return Arrays.asList(args).contains("--" + name);
    }
}

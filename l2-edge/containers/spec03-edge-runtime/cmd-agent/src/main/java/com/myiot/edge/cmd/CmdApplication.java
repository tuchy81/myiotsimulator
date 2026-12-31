package com.myiot.edge.cmd;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class CmdApplication {
    public static void main(String[] args) {
        // R9 read_only: true에서 /tmp는 noexec tmpfs다. SQLite 네이티브 라이브러리는 이력 볼륨에 풀어 올린다
        if (System.getProperty("org.sqlite.tmpdir") == null) {
            String dir = System.getenv().getOrDefault("CMD_DATA_DIR", "/var/lib/iiot/cmd");
            if (new java.io.File(dir).canWrite()) System.setProperty("org.sqlite.tmpdir", dir);
        }
        SpringApplication.run(CmdApplication.class, args);
    }
}

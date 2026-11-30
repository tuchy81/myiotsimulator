package com.myiot.site.extadapter;

import com.myiot.contracts.Json;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 소스 목록을 주기적으로 읽는다 (스펙 04 §7 "소스별 매핑은 콘솔에서 등록한다").
 * 콘솔: GET {EXT_CONSOLE_URL}/api/internal/ext-sources, 헤더 X-Internal-Token.
 * EXT_SOURCES_FILE이 있으면 콘솔 대신 그 JSON 파일을 읽는다 (단독 실행).
 * 읽지 못하면 마지막으로 읽은 목록을 그대로 쓴다.
 */
@Component
public class SourceLoader {
    private static final Logger log = LoggerFactory.getLogger(SourceLoader.class);
    static final String PATH = "/api/internal/ext-sources";
    static final String TOKEN_HEADER = "X-Internal-Token";

    private final ExtProperties props;
    private final AdapterService adapter;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private byte[] lastBody;
    private String lastFailure;

    public SourceLoader(ExtProperties props, AdapterService adapter) {
        this.props = props;
        this.adapter = adapter;
    }

    @Scheduled(fixedDelayString = "${ext.sources-poll-ms}", initialDelay = 1000)
    public void poll() {
        try {
            byte[] body = fetch();
            List<ExtSource> list = Json.readList(body, ExtSource.class);
            // 내용이 같으면 바뀌는 것이 없다 (시작에 실패한 소스만 다시 시도한다)
            adapter.applySources(list);
            if (!Arrays.equals(body, lastBody)) log.info("loaded {} ext sources from {}", list.size(), origin());
            lastBody = body;
            lastFailure = null;
        } catch (Exception e) {
            String msg = origin() + ": " + e.getMessage();
            if (!msg.equals(lastFailure)) log.warn("cannot load ext sources ({}), keeping the last good list", msg);
            lastFailure = msg;
            adapter.sourcesFailed(msg);
        }
    }

    private boolean fileMode() {
        return props.sourcesFile() != null && !props.sourcesFile().isBlank();
    }

    private String origin() {
        return fileMode() ? props.sourcesFile() : props.consoleUrl() + PATH;
    }

    private byte[] fetch() throws Exception {
        if (fileMode()) return Files.readAllBytes(Path.of(props.sourcesFile()));
        String base = props.consoleUrl().endsWith("/") ? props.consoleUrl().substring(0, props.consoleUrl().length() - 1) : props.consoleUrl();
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + PATH))
                .timeout(Duration.ofSeconds(5))
                .header(TOKEN_HEADER, props.consoleToken())
                .header("Accept", "application/json")
                .GET().build();
        HttpResponse<byte[]> res = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (res.statusCode() != 200) throw new IllegalStateException("HTTP " + res.statusCode());
        return res.body();
    }
}

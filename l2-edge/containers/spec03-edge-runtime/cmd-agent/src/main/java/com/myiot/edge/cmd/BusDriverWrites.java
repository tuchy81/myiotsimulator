package com.myiot.edge.cmd;

import com.myiot.contracts.Json;
import com.myiot.contracts.Topics;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.payload.CmdWrite;
import com.myiot.contracts.payload.CmdWriteResult;
import com.myiot.edge.common.CollectorApi;
import com.myiot.edge.common.InternalApi;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 쓰기 대행의 로컬 버스 구현 (INTERFACES §1.5). cmd/write를 QoS 1로 내고 cmd/result/{dev}에서 같은 writeId를 기다린다.
 * 허용 여부(allowWrite)는 그 드라이버의 수집 호스트 {@code GET /internal/stats}의 allowWrite·장치별 writeProxy로 본다
 * (C15가 템플릿의 COLLECTOR_ALLOW_WRITE = 엣지 설정 allowWrite ∧ 팩 write 선언으로 넣은 값. 커넥터 파일에는 allowWrite가 없다).
 * 5초 동안 캐시한다. 수집 호스트에 닿지 않으면 모름(null).
 */
public final class BusDriverWrites implements DriverWrites {
    private static final Logger log = LoggerFactory.getLogger(BusDriverWrites.class);
    static final long CACHE_MS = 5000;

    private record Cached(CollectorApi.Stats stats, long at) {}

    private final BiConsumer<String, byte[]> publish;
    private final Function<String, CollectorApi.Stats> statsFetcher;
    private final LongSupplier clock;
    private final Map<String, CompletableFuture<CmdWriteResult>> pending = new ConcurrentHashMap<>();
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    public BusDriverWrites(BiConsumer<String, byte[]> publish, Function<String, CollectorApi.Stats> statsFetcher, LongSupplier clock) {
        this.publish = publish;
        this.statsFetcher = statsFetcher;
        this.clock = clock;
    }

    /** HTTP로 수집 호스트 통계를 읽는 기본 구현. urlTemplate의 %s = 드라이버 이름. */
    public static Function<String, CollectorApi.Stats> http(String urlTemplate) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
        return name -> {
            try {
                HttpResponse<byte[]> r = http.send(HttpRequest.newBuilder(URI.create(String.format(urlTemplate, name) + InternalApi.STATS))
                        .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
                return r.statusCode() == 200 ? Json.read(r.body(), CollectorApi.Stats.class) : null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception e) {
                log.debug("collector-{} stats unavailable: {}", name, e.toString());
                return null;
            }
        };
    }

    @Override
    public Boolean allowWrite(EdgeConfig.Device device) {
        String name = device.connector();
        long now = clock.getAsLong();
        Cached c = cache.get(name);
        if (c == null || now - c.at() > CACHE_MS) {
            CollectorApi.Stats s = statsFetcher.apply(name);
            c = new Cached(s, now);
            if (s != null) cache.put(name, c);
            else cache.remove(name);
        }
        return decide(c.stats(), device.deviceId());
    }

    static Boolean decide(CollectorApi.Stats s, String deviceId) {
        if (s == null) return null;
        if (!s.allowWrite()) return Boolean.FALSE;
        if (s.devices() == null) return null;
        for (CollectorApi.Device d : s.devices()) if (deviceId.equals(d.deviceId())) return d.writeProxy();
        return null; // 그 장치를 아직 맡지 않았다 (설정 반영 전)
    }

    @Override
    public CmdWriteResult write(CmdWrite w, long waitUntilTs) throws InterruptedException {
        CompletableFuture<CmdWriteResult> f = new CompletableFuture<>();
        pending.put(w.writeId(), f);
        try {
            publish.accept(Topics.Local.cmdWrite(w.deviceId()), Json.write(w));
            long wait = Math.max(0, waitUntilTs - clock.getAsLong());
            return f.get(wait, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return null;
        } catch (java.util.concurrent.ExecutionException e) {
            return null;
        } finally {
            pending.remove(w.writeId());
        }
    }

    /** local/v1/cmd/result/{dev} 수신. 기다리는 writeId가 아니면 버린다 (중복 회신 등). */
    public void onResult(String topic, byte[] payload) {
        CmdWriteResult r;
        try {
            r = Json.read(payload, CmdWriteResult.class);
        } catch (RuntimeException e) {
            log.warn("invalid cmd/result on {}", topic);
            return;
        }
        CompletableFuture<CmdWriteResult> f = r.writeId() == null ? null : pending.get(r.writeId());
        if (f != null) f.complete(r);
        else log.debug("cmd/result for unknown writeId {} ignored", r.writeId());
    }
}

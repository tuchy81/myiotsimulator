package com.myiot.edge.driver.lora;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient;
import java.net.URI;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * LNS 브로커 접속 하나 (스펙 03 §5.2 lora). MQTT 3.1.1(LNS 호환), 재접속 1–30초 지수 백오프, 접속할 때마다 필터를 다시 구독한다.
 * HiveMQ 자동 재접속은 접속 전에 close()하면 멈추지 않아 스레드가 남으므로(driver-tck T8) 재접속을 직접 예약하고 close()에서 끊는다.
 * Netty 이벤트 루프와 콜백 스케줄러도 공용 풀 대신 이 접속 전용 데몬 스레드로 두고 close()에서 내린다.
 */
final class LoraBroker implements LoraHub.Broker {
    private final Mqtt3AsyncClient client;
    private final Set<String> filters = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService retry = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "lora-reconnect");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService netty = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "lora-netty");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService app = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "lora-callback");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean connected;
    private volatile boolean closed;
    private long backoffMs = 1000;

    LoraBroker(String brokerUrl, Consumer<byte[]> onMessage) {
        URI u = URI.create(brokerUrl);
        var b = MqttClient.builder().useMqttVersion3()
                .identifier("iiot-lora-" + UUID.randomUUID().toString().substring(0, 8))
                .serverHost(u.getHost()).serverPort(u.getPort() < 0 ? 1883 : u.getPort())
                .executorConfig().nettyExecutor(netty).nettyThreads(1)
                .applicationScheduler(io.reactivex.schedulers.Schedulers.from(app)).applyExecutorConfig();
        if ("mqtts".equals(u.getScheme()) || "ssl".equals(u.getScheme())) b = b.sslWithDefaultConfig();
        client = b.addConnectedListener(c -> {
                    if (closed) {
                        client().disconnect();
                        return;
                    }
                    connected = true;
                    synchronized (this) {
                        backoffMs = 1000;
                    }
                    for (String f : filters) subscribeNow(f);
                })
                .addDisconnectedListener(c -> {
                    connected = false;
                    if (!closed) scheduleReconnect();
                })
                .buildAsync();
        client.publishes(MqttGlobalPublishFilter.ALL, p -> onMessage.accept(p.getPayloadAsBytes()));
        connect();
    }

    private Mqtt3AsyncClient client() {
        return client;
    }

    private void connect() {
        if (closed) return;
        client.connectWith().cleanSession(true).keepAlive(30).send(); // 실패하면 DisconnectedListener가 다음 시도를 예약한다
    }

    private synchronized void scheduleReconnect() {
        long d = backoffMs;
        backoffMs = Math.min(backoffMs * 2, 30_000);
        try {
            retry.schedule(this::connect, d, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            // 닫힘
        }
    }

    private void subscribeNow(String f) {
        client.subscribeWith().topicFilter(f).qos(MqttQos.AT_LEAST_ONCE).send();
    }

    @Override
    public void addFilter(String filter) {
        if (filters.add(filter) && connected) subscribeNow(filter);
    }

    @Override
    public boolean connected() {
        return connected;
    }

    @Override
    public void close() {
        closed = true;
        retry.shutdownNow();
        if (client.getState().isConnected()) {
            try {
                client.disconnect().get(3, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // 이미 끊김
            }
        }
        netty.shutdownNow();
        app.shutdownNow();
    }
}

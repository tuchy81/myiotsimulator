package com.myiot.edge.cmdstub;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.myiot.contracts.Json;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.CmdAck;
import com.myiot.contracts.tls.CertIdentity;
import com.myiot.contracts.tls.Pem;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

/** local/v1/cmd/req 구독 → 검증 → local/v1/cmd/ack 발행. PLC에는 쓰지 않는다. */
@Component
public class CmdStubRunner implements CommandLineRunner {
    private static final Logger log = LoggerFactory.getLogger(CmdStubRunner.class);

    @Value("${stub.local-bus.url}") String url;
    @Value("${stub.local-bus.user}") String user;
    @Value("${stub.local-bus.password}") String password;
    @Value("${stub.edge-cert}") String edgeCert;
    @Value("${stub.public-key}") String publicKey;
    @Value("${stub.kid}") String kid;
    @Value("${stub.force-reason}") String forceReason;

    private final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor();
    private Mqtt5AsyncClient client;

    @Override
    public void run(String... args) throws Exception {
        CertIdentity id = CertIdentity.fromFile(Path.of(edgeCert));
        CommandVerifier verifier = new CommandVerifier(Map.of(kid, Pem.ed25519PublicKey(Path.of(publicKey))),
                id.group(), id.id(), forceReason, System::currentTimeMillis);
        log.warn("cmd-stub (DEV ONLY, no PLC writes) for {}/{} kid={}{}", id.group(), id.id(), kid,
                forceReason == null || forceReason.isBlank() ? "" : " forceReason=" + forceReason);

        URI u = URI.create(url);
        client = MqttClient.builder().useMqttVersion5().identifier(user)
                .serverHost(u.getHost()).serverPort(u.getPort() < 0 ? 1883 : u.getPort())
                .simpleAuth().username(user).password(password.getBytes(StandardCharsets.UTF_8)).applySimpleAuth()
                .automaticReconnect().initialDelay(1, TimeUnit.SECONDS).maxDelay(30, TimeUnit.SECONDS).applyAutomaticReconnect()
                .addConnectedListener(c -> client.subscribeWith().topicFilter(Topics.Local.CMD_REQ).qos(MqttQos.AT_LEAST_ONCE).send())
                .buildAsync();
        client.publishes(MqttGlobalPublishFilter.ALL, p -> {
            String jws = new String(p.getPayloadAsBytes(), StandardCharsets.US_ASCII);
            List<CmdAck> acks = verifier.handle(jws);
            log.info("command {} → {}", acks.get(0).commandId(), acks.stream().map(a -> a.stage() + (a.reasonCode() == null ? "" : "(" + a.reasonCode() + ")")).toList());
            for (int i = 0; i < acks.size(); i++) {
                CmdAck a = acks.get(i);
                exec.schedule(() -> client.publishWith().topic(Topics.Local.CMD_ACK).qos(MqttQos.AT_LEAST_ONCE).payload(Json.write(a)).send(),
                        i * 200L, TimeUnit.MILLISECONDS);
            }
        });
        client.connectWith().cleanStart(false).sessionExpiryInterval(120).send();
        Thread keepAlive = new Thread(() -> {
            try {
                Thread.currentThread().join();
            } catch (InterruptedException ignored) {
                // 종료
            }
        }, "keep-alive");
        keepAlive.start();
    }

    @PreDestroy
    void stop() {
        exec.shutdownNow();
        if (client != null) client.disconnect();
    }
}

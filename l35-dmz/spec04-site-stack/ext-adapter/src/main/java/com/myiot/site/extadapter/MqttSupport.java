package com.myiot.site.extadapter;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttClientSslConfig;
import com.hivemq.client.mqtt.mqtt5.Mqtt5ClientBuilder;
import com.myiot.contracts.tls.TlsMaterial;
import java.nio.file.Path;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** 사이트 브로커 접속 공통 (리스너 8884, mTLS, 어댑터 인증서 하나를 모든 연결이 같이 쓴다). */
@Component
public class MqttSupport {
    private final ExtProperties props;
    private MqttClientSslConfig ssl;

    public MqttSupport(ExtProperties props) {
        this.props = props;
    }

    private synchronized MqttClientSslConfig ssl() throws Exception {
        if (ssl == null) {
            ssl = MqttClientSslConfig.builder()
                    .keyManagerFactory(TlsMaterial.keyManagerFactory(Path.of(props.cert()), Path.of(props.key())))
                    .trustManagerFactory(TlsMaterial.trustManagerFactory(Path.of(props.ca())))
                    .handshakeTimeout(15, TimeUnit.SECONDS)
                    .build();
        }
        return ssl;
    }

    public Mqtt5ClientBuilder builder(String clientId) throws Exception {
        var uri = props.mqttUri();
        return MqttClient.builder()
                .useMqttVersion5()
                .identifier(clientId)
                .serverHost(uri.getHost())
                .serverPort(uri.getPort() > 0 ? uri.getPort() : 8884)
                .sslConfig(ssl());
    }

    /** 재접속 지연: 1초부터 두 배씩 최대 60초, 지터 ±20% (스펙 00 §5.1). */
    public static long backoffMs(int attempts) {
        long base = Math.min(60_000L, 1000L << Math.min(Math.max(attempts, 0), 6));
        return (long) (base * (0.8 + 0.4 * ThreadLocalRandom.current().nextDouble()));
    }
}

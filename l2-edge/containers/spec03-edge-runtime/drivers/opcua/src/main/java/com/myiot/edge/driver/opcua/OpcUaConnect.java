package com.myiot.edge.driver.opcua;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.myiot.edge.spi.DriverException;
import java.net.ConnectException;
import java.net.URI;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.api.config.OpcUaClientConfig;
import org.eclipse.milo.opcua.stack.client.DiscoveryClient;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;

/** 보안 정책 None 엔드포인트에 붙는다 (스펙 03 §5.2: 이 빌드는 None만). 서버가 돌려준 호스트 이름 대신 설정한 주소로 붙는다. */
final class OpcUaConnect {
    private OpcUaConnect() {}

    static OpcUaClient connect(String endpoint, String appName, String appUri, int requestTimeoutMs) throws DriverException {
        if (endpoint == null || !endpoint.startsWith("opc.tcp://")) throw new DriverException("config", "endpoint must be opc.tcp://…: " + endpoint);
        OpcUaDriverFactory.acquire();
        boolean ok = false;
        try {
            URI uri = URI.create(endpoint);
            List<EndpointDescription> eps = DiscoveryClient.getEndpoints(endpoint).get(10, TimeUnit.SECONDS);
            EndpointDescription ep = eps.stream().filter(e -> SecurityPolicy.None.getUri().equals(e.getSecurityPolicyUri())).findFirst()
                    .orElseThrow(() -> new DriverException("security", "no SecurityPolicy None endpoint at " + endpoint));
            ep = EndpointUtil.updateUrl(ep, uri.getHost(), uri.getPort() < 0 ? 4840 : uri.getPort());
            OpcUaClient c = OpcUaClient.create(OpcUaClientConfig.builder().setEndpoint(ep)
                    .setApplicationName(LocalizedText.english(appName)).setApplicationUri(appUri)
                    .setRequestTimeout(uint(requestTimeoutMs)).build());
            c.connect().get(10, TimeUnit.SECONDS);
            ok = true;
            return c;
        } catch (DriverException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DriverException("interrupted", "connect interrupted");
        } catch (ExecutionException e) {
            Throwable c = e.getCause() == null ? e : e.getCause();
            throw new DriverException(c instanceof ConnectException ? "refused" : "connect", String.valueOf(c.getMessage()), c);
        } catch (TimeoutException e) {
            throw new DriverException("timeout", "connect timeout " + endpoint);
        } catch (Exception e) {
            throw new DriverException("connect", String.valueOf(e.getMessage()), e);
        } finally {
            if (!ok) OpcUaDriverFactory.release();
        }
    }

    static void disconnect(OpcUaClient c) {
        if (c == null) return;
        try {
            c.disconnect().get(3, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // 이미 끊김
        } finally {
            OpcUaDriverFactory.release();
        }
    }
}

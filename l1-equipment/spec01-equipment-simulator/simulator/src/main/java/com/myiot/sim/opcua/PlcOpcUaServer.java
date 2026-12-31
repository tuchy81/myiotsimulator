package com.myiot.sim.opcua;

import com.myiot.sim.engine.VirtualPlc;
import com.myiot.sim.protocol.CommandAreaAccess;
import com.myiot.sim.protocol.ProtocolContext;
import com.myiot.sim.protocol.ProtocolFaults;
import com.myiot.sim.protocol.ProtocolServer;
import java.io.File;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.api.config.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.identity.AnonymousIdentityValidator;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.DefaultTrustListManager;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.structured.BuildInfo;
import org.eclipse.milo.opcua.stack.server.EndpointConfiguration;
import org.eclipse.milo.opcua.stack.server.security.DefaultServerCertificateValidator;

/**
 * 가상 PLC 1대의 OPC UA 서버 (Eclipse Milo). 엔드포인트 {@code opc.tcp://{host}:{port}}, 보안 None, 익명 (스펙 00 §3.1 개발 기준).
 * 접속 끊기 장애에서는 서버를 내리고, 복귀할 때 새로 만든다. 프로토콜 서버 SPI 이름은 {@code opcua} (B16-9).
 */
public final class PlcOpcUaServer implements ProtocolServer {
    private final VirtualPlc plc;
    private final List<String> hosts;
    private final int port;
    private final CommandAreaAccess cmd;
    private final ProtocolFaults faults;
    private OpcUaServer server;
    private PlcNamespace namespace;

    public PlcOpcUaServer(VirtualPlc plc, List<String> hosts, int port) {
        this(plc, hosts, port, new CommandAreaAccess(plc), ProtocolFaults.of(plc));
    }

    public PlcOpcUaServer(ProtocolContext ctx) {
        this(ctx.plc(), ctx.advertisedHosts().isEmpty() ? List.of("localhost") : ctx.advertisedHosts(), ctx.port(),
                ctx.commandArea(), ctx.faults());
    }

    private PlcOpcUaServer(VirtualPlc plc, List<String> hosts, int port, CommandAreaAccess cmd, ProtocolFaults faults) {
        this.plc = plc;
        this.hosts = hosts;
        this.port = port;
        this.cmd = cmd;
        this.faults = faults;
    }

    @Override
    public synchronized void start() throws Exception {
        if (server != null) return;
        Set<EndpointConfiguration> endpoints = new LinkedHashSet<>();
        for (String host : hosts) {
            endpoints.add(EndpointConfiguration.newBuilder()
                    .setBindAddress("0.0.0.0")
                    .setHostname(host)
                    .setPath("")
                    .setBindPort(port)
                    .setSecurityPolicy(SecurityPolicy.None)
                    .setSecurityMode(MessageSecurityMode.None)
                    .setTransportProfile(TransportProfile.TCP_UASC_UABINARY)
                    .addTokenPolicies(OpcUaServerConfig.USER_TOKEN_POLICY_ANONYMOUS)
                    .build());
        }
        File pki = new File(System.getProperty("java.io.tmpdir"), "sim-opcua-pki/" + plc.deviceId);
        if (!pki.exists() && !pki.mkdirs()) throw new IllegalStateException("PKI 디렉터리를 만들 수 없다: " + pki);
        DefaultTrustListManager trust = new DefaultTrustListManager(pki);
        OpcUaServerConfig config = OpcUaServerConfig.builder()
                .setApplicationUri("urn:myiot:sim:" + plc.deviceId)
                .setApplicationName(LocalizedText.english("IIoT Equipment Simulator " + plc.deviceId))
                .setProductUri("urn:myiot:sim")
                .setEndpoints(endpoints)
                .setBuildInfo(new BuildInfo("urn:myiot:sim", "myiot", "equipment-simulator", "1.0.0", "", DateTime.now()))
                .setCertificateManager(new DefaultCertificateManager())
                .setTrustListManager(trust)
                .setCertificateValidator(new DefaultServerCertificateValidator(trust))
                .setIdentityValidator(AnonymousIdentityValidator.INSTANCE)
                .build();
        OpcUaServer s = new OpcUaServer(config);
        // 네임스페이스 번호를 설정값에 맞춘다 (0 = OPC UA, 1 = 서버, 그 뒤는 자리 채움)
        int next = s.getNamespaceTable().toArray().length;
        if (next > plc.namespaceIndex) throw new IllegalStateException(plc.deviceId + ": namespaceIndex " + plc.namespaceIndex + " 를 쓸 수 없다");
        for (int i = next; i < plc.namespaceIndex; i++) s.getNamespaceTable().addUri("urn:myiot:sim:reserved:" + i);
        PlcNamespace ns = new PlcNamespace(s, plc, cmd, faults);
        if (ns.getNamespaceIndex().intValue() != plc.namespaceIndex)
            throw new IllegalStateException(plc.deviceId + ": 네임스페이스 번호가 " + ns.getNamespaceIndex() + " 로 잡혔다");
        ns.startup();
        s.startup().get(30, TimeUnit.SECONDS);
        server = s;
        namespace = ns;
    }

    public synchronized void stop() {
        if (server == null) return;
        try {
            namespace.shutdown();
            server.shutdown().get(10, TimeUnit.SECONDS);
        } catch (Exception ignore) {
            // 내리는 중 오류는 무시
        }
        server = null;
        namespace = null;
    }

    @Override
    public void close() { stop(); }

    @Override
    public synchronized boolean isRunning() { return server != null; }

    public synchronized int sessions() {
        return server == null ? 0 : server.getSessionManager().getAllSessions().size();
    }

    @Override
    public int clients() { return sessions(); }

    public int port() { return port; }

    @Override
    public String endpoint() { return "opc.tcp://" + hosts.get(0) + ":" + port; }

    public int namespaceIndex() { return plc.namespaceIndex; }

    public String namespaceUri() { return PlcNamespace.URI_PREFIX + plc.deviceId; }
}

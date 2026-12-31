package com.myiot.edge.linktck;

import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.edge.cmdlink.CommandField;
import java.io.File;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.api.DataItem;
import org.eclipse.milo.opcua.sdk.server.api.ManagedNamespaceWithLifecycle;
import org.eclipse.milo.opcua.sdk.server.api.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.api.config.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.identity.AnonymousIdentityValidator;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilters;
import org.eclipse.milo.opcua.stack.core.Identifiers;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.DefaultTrustListManager;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.structured.BuildInfo;
import org.eclipse.milo.opcua.stack.server.EndpointConfiguration;
import org.eclipse.milo.opcua.stack.server.security.DefaultServerCertificateValidator;

/**
 * OPC UA 가짜 PLC (Eclipse Milo 서버, 보안 None, 익명): command.base 노드 아래 같은 이름의 명령 영역 노드
 * ({@code base + ."CMD_REQ"}, 아키텍처 §10.1)와 태그 addr 노드를 만들고 값은 {@link FakePlc}에서 읽고 쓴다.
 * 스펙 01 시뮬레이터 PlcNamespace와 같은 방식이다. 네임스페이스 번호는 base의 ns에 맞춘다.
 */
public final class OpcUaHarness extends Harness.FakePlcHarness {
    private OpcUaServer server;
    private Ns ns;
    private File pki;

    @Override
    protected String start(EdgeConfig.Device dev) throws Exception {
        NodeId base = NodeId.parse(dev.command().base());
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        EndpointConfiguration ep = EndpointConfiguration.newBuilder().setBindAddress("127.0.0.1").setHostname("127.0.0.1").setPath("")
                .setBindPort(port).setSecurityPolicy(SecurityPolicy.None).setSecurityMode(MessageSecurityMode.None)
                .setTransportProfile(TransportProfile.TCP_UASC_UABINARY).addTokenPolicies(OpcUaServerConfig.USER_TOKEN_POLICY_ANONYMOUS).build();
        pki = Files.createTempDirectory("tck-opcua-pki").toFile();
        DefaultTrustListManager trust = new DefaultTrustListManager(pki);
        OpcUaServerConfig cfg = OpcUaServerConfig.builder().setApplicationUri("urn:iiot:cmdlink-tck:plc")
                .setApplicationName(LocalizedText.english("cmdlink-tck fake PLC")).setProductUri("urn:iiot:cmdlink-tck")
                .setEndpoints(Set.of(ep)).setBuildInfo(new BuildInfo("urn:iiot:cmdlink-tck", "myiot", "cmdlink-tck", "1.0.0", "", DateTime.now()))
                .setCertificateManager(new DefaultCertificateManager()).setTrustListManager(trust)
                .setCertificateValidator(new DefaultServerCertificateValidator(trust))
                .setIdentityValidator(AnonymousIdentityValidator.INSTANCE).build();
        OpcUaServer s = new OpcUaServer(cfg);
        int want = base.getNamespaceIndex().intValue();
        // 0 = OPC UA, 1 = 서버(applicationUri). 자리 채움 URI를 넣어 다음 번호가 want가 되게 한다
        int next = s.getNamespaceTable().toArray().length;
        if (want < next) throw new IllegalStateException("command.base namespace " + want + " is reserved by the server (use ns>=" + next + ")");
        for (int i = next; i < want; i++) s.getNamespaceTable().addUri("urn:iiot:cmdlink-tck:reserved:" + i);
        ns = new Ns(s, dev, base);
        if (ns.getNamespaceIndex().intValue() != want)
            throw new IllegalStateException("fake PLC namespace index is " + ns.getNamespaceIndex() + ", command.base wants " + want
                    + " (table " + java.util.Arrays.toString(s.getNamespaceTable().toArray()) + ")");
        ns.startup();
        s.startup().get(30, TimeUnit.SECONDS);
        server = s;
        return "opc.tcp://127.0.0.1:" + port;
    }

    /** 명령 영역·태그 노드. */
    final class Ns extends ManagedNamespaceWithLifecycle {
        private final org.eclipse.milo.opcua.sdk.server.util.SubscriptionModel sub;

        Ns(OpcUaServer s, EdgeConfig.Device dev, NodeId base) {
            super(s, "urn:iiot:cmdlink-tck:plc:cmd-area"); // applicationUri와 달라야 한다 (같으면 서버 네임스페이스 1번을 받는다)
            sub = new org.eclipse.milo.opcua.sdk.server.util.SubscriptionModel(s, this);
            getLifecycleManager().addLifecycle(sub);
            getLifecycleManager().addStartupTask(() -> {
                String b = String.valueOf(base.getIdentifier());
                for (CommandField f : CommandField.values()) {
                    UaVariableNode n = node(b + ".\"" + f.name() + "\"", switch (f.type()) {
                        case UINT16 -> Identifiers.UInt16;
                        case BOOL -> Identifiers.Boolean;
                        case REAL -> Identifiers.Float;
                    }, f.dir() == CommandField.Dir.WRITE);
                    n.getFilterChain().addLast(
                            AttributeFilters.getValue(ctx -> {
                                Object v = plc.get(f);
                                return new DataValue(new Variant(f.type() == CommandField.Type.UINT16 ? Unsigned.ushort(((Number) v).intValue()) : v),
                                        StatusCode.GOOD, DateTime.now(), DateTime.now());
                            }),
                            AttributeFilters.setValue((ctx, dv) -> plc.set(f, dv.getValue().getValue())));
                }
                for (EdgeConfig.Tag t : dev.tags()) {
                    NodeId id = NodeId.parse(t.addr());
                    String tag = t.tag();
                    UaVariableNode n = node(String.valueOf(id.getIdentifier()), Identifiers.Float, true);
                    n.getFilterChain().addLast(AttributeFilters.getValue(ctx ->
                            new DataValue(new Variant((float) plc.tag(tag)), StatusCode.GOOD, DateTime.now(), DateTime.now())));
                }
            });
        }

        private UaVariableNode node(String id, NodeId type, boolean writable) {
            UaVariableNode n = new UaVariableNode.UaVariableNodeBuilder(getNodeContext()).setNodeId(newNodeId(id))
                    .setAccessLevel(writable ? AccessLevel.READ_WRITE : AccessLevel.READ_ONLY)
                    .setUserAccessLevel(writable ? AccessLevel.READ_WRITE : AccessLevel.READ_ONLY)
                    .setBrowseName(newQualifiedName(id)).setDisplayName(LocalizedText.english(id)).setDataType(type)
                    .setTypeDefinition(Identifiers.BaseDataVariableType).build();
            getNodeManager().addNode(n);
            return n;
        }

        @Override
        public void onDataItemsCreated(List<DataItem> items) { sub.onDataItemsCreated(items); }

        @Override
        public void onDataItemsModified(List<DataItem> items) { sub.onDataItemsModified(items); }

        @Override
        public void onDataItemsDeleted(List<DataItem> items) { sub.onDataItemsDeleted(items); }

        @Override
        public void onMonitoringModeChanged(List<MonitoredItem> items) { sub.onMonitoringModeChanged(items); }
    }

    @Override
    public void close() {
        try {
            if (ns != null) ns.shutdown();
            if (server != null) server.shutdown().get(10, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // 내리는 중
        }
        try {
            Stack.releaseSharedResources(2, TimeUnit.SECONDS);
        } catch (RuntimeException ignored) {
            // 이미 풀렸다
        }
        if (pki != null) deleteTree(pki);
    }

    private static void deleteTree(File f) {
        File[] c = f.listFiles();
        if (c != null) for (File x : c) deleteTree(x);
        f.delete();
    }
}

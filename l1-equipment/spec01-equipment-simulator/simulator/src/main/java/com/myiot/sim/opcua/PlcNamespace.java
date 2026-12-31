package com.myiot.sim.opcua;

import com.myiot.contracts.CommandArea;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.TagType;
import com.myiot.sim.command.CmdField;
import com.myiot.sim.engine.Tag;
import com.myiot.sim.engine.TagSnapshot;
import com.myiot.sim.engine.VirtualPlc;
import com.myiot.sim.protocol.CommandAreaAccess;
import com.myiot.sim.protocol.ProtocolFaults;
import java.util.Date;
import java.util.List;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.api.DataItem;
import org.eclipse.milo.opcua.sdk.server.api.ManagedNamespaceWithLifecycle;
import org.eclipse.milo.opcua.sdk.server.api.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.nodes.UaFolderNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilters;
import org.eclipse.milo.opcua.sdk.server.util.SubscriptionModel;
import org.eclipse.milo.opcua.stack.core.Identifiers;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.EUInformation;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteValue;

/**
 * 가상 PLC 1대의 주소 공간 (스펙 00 §3.1, §3.3).
 * 노드 ID는 문자열 식별자이고 태그 이름 그대로다: {@code ns=3;s="DB10"."Weld"."Current"}.
 * 값은 읽을 때마다 엔진에서 가져온다 (Value, StatusCode, SourceTimestamp).
 */
final class PlcNamespace extends ManagedNamespaceWithLifecycle {
    static final String URI_PREFIX = "urn:myiot:sim:plc:";
    private static final long UNCERTAIN = 0x40000000L;
    private static final long BAD = 0x80000000L;

    /** noResponse 장애 중 Read·Write를 붙잡아 두는 최대 시간. 그 뒤에는 응답한다 (Milo 요청 누수 방지). */
    private static final long NO_RESPONSE_MAX_MS = 120_000;

    private final VirtualPlc plc;
    private final CommandAreaAccess cmd;
    private final ProtocolFaults faults;
    private final SubscriptionModel subscriptionModel;

    PlcNamespace(OpcUaServer server, VirtualPlc plc, CommandAreaAccess cmd, ProtocolFaults faults) {
        super(server, URI_PREFIX + plc.deviceId);
        this.plc = plc;
        this.cmd = cmd;
        this.faults = faults;
        this.subscriptionModel = new SubscriptionModel(server, this);
        getLifecycleManager().addLifecycle(subscriptionModel);
        getLifecycleManager().addStartupTask(this::createNodes);
    }

    private void createNodes() {
        UaFolderNode root = folder(plc.deviceId, plc.deviceId);
        root.addReference(new Reference(root.getNodeId(), Identifiers.Organizes, Identifiers.ObjectsFolder.expanded(), false));
        UaFolderNode tagsFolder = folder(plc.deviceId + ".Tags", "Tags");
        root.addOrganizes(tagsFolder);
        UaFolderNode cmdFolder = folder(plc.deviceId + ".Cmd", "Cmd");
        root.addOrganizes(cmdFolder);

        for (Tag t : plc.tagDefs()) {
            UaVariableNode node = new UaVariableNode.UaVariableNodeBuilder(getNodeContext())
                    .setNodeId(newNodeId(t.name))
                    .setAccessLevel(AccessLevel.READ_WRITE)
                    .setUserAccessLevel(AccessLevel.READ_WRITE)
                    .setBrowseName(newQualifiedName(t.name))
                    .setDisplayName(LocalizedText.english(t.name))
                    .setDataType(dataType(t.type))
                    .setTypeDefinition(t.unit == null ? Identifiers.BaseDataVariableType : Identifiers.AnalogItemType)
                    .setMinimumSamplingInterval(100.0)
                    .build();
            String name = t.name;
            node.getFilterChain().addLast(
                    AttributeFilters.getValue(ctx -> tagValue(name)),
                    AttributeFilters.setValue((ctx, dv) -> plc.setManual(name, dv.getValue().getValue(), System.currentTimeMillis())));
            getNodeManager().addNode(node);
            tagsFolder.addOrganizes(node);
            if (t.unit != null) addEngineeringUnits(node, t);
        }

        for (CmdField f : CmdField.values()) {
            String id = CommandArea.node(plc.commandBase, f.name());
            UaVariableNode node = new UaVariableNode.UaVariableNodeBuilder(getNodeContext())
                    .setNodeId(newNodeId(id))
                    .setAccessLevel(f.edgeWritable ? AccessLevel.READ_WRITE : AccessLevel.READ_ONLY)
                    .setUserAccessLevel(f.edgeWritable ? AccessLevel.READ_WRITE : AccessLevel.READ_ONLY)
                    .setBrowseName(newQualifiedName(id))
                    .setDisplayName(LocalizedText.english(id))
                    .setDataType(switch (f.kind) {
                        case UINT16 -> Identifiers.UInt16;
                        case BOOL -> Identifiers.Boolean;
                        case REAL -> Identifiers.Float;
                    })
                    .setTypeDefinition(Identifiers.BaseDataVariableType)
                    .setMinimumSamplingInterval(50.0)
                    .build();
            node.getFilterChain().addLast(
                    AttributeFilters.getValue(ctx -> cmdValue(f)),
                    AttributeFilters.setValue((ctx, dv) -> cmd.write(f, dv.getValue().getValue())));
            getNodeManager().addNode(node);
            cmdFolder.addOrganizes(node);
        }
    }

    private UaFolderNode folder(String id, String name) {
        UaFolderNode f = new UaFolderNode(getNodeContext(), newNodeId(id), newQualifiedName(name), LocalizedText.english(name));
        getNodeManager().addNode(f);
        return f;
    }

    /** 단위는 노드의 EngineeringUnits 속성으로 낸다 (스펙 00 §3.1). */
    private void addEngineeringUnits(UaVariableNode node, Tag t) {
        EUInformation eu = new EUInformation("urn:myiot:sim:units", -1, LocalizedText.english(t.unit), LocalizedText.english(t.unit));
        UaVariableNode prop = new UaVariableNode.UaVariableNodeBuilder(getNodeContext())
                .setNodeId(newNodeId(t.name + ".EngineeringUnits"))
                .setAccessLevel(AccessLevel.READ_ONLY)
                .setUserAccessLevel(AccessLevel.READ_ONLY)
                .setBrowseName(new QualifiedName(0, "EngineeringUnits"))
                .setDisplayName(LocalizedText.english("EngineeringUnits"))
                .setDataType(Identifiers.EUInformation)
                .setTypeDefinition(Identifiers.PropertyType)
                .build();
        prop.setValue(new DataValue(new Variant(ExtensionObject.encode(getServer().getSerializationContext(), eu))));
        getNodeManager().addNode(prop);
        node.addReference(new Reference(node.getNodeId(), Identifiers.HasProperty, prop.getNodeId().expanded(), true));
    }

    private static NodeId dataType(TagType t) {
        return switch (t) {
            case BOOL -> Identifiers.Boolean;
            case INT32 -> Identifiers.Int32;
            case INT64 -> Identifiers.Int64;
            case FLOAT -> Identifiers.Float;
            case DOUBLE -> Identifiers.Double;
            case STRING -> Identifiers.String;
        };
    }

    private DataValue tagValue(String name) {
        TagSnapshot s = plc.read(name);
        StatusCode sc = s.quality() == Quality.GOOD ? StatusCode.GOOD
                : new StatusCode(s.quality() == Quality.UNCERTAIN ? UNCERTAIN : BAD);
        return new DataValue(new Variant(s.value()), sc, new DateTime(new Date(s.sourceTsMs())), DateTime.now());
    }

    private DataValue cmdValue(CmdField f) {
        long now = System.currentTimeMillis();
        Object v = cmd.read(f);
        Object typed = switch (f.kind) {
            case UINT16 -> Unsigned.ushort((Integer) v);
            default -> v;
        };
        return new DataValue(new Variant(typed), StatusCode.GOOD, new DateTime(new Date(now + plc.skewMs())), DateTime.now());
    }

    // slow 장애: Read·Write 서비스 응답을 늦춘다 (스펙 01 §5). noResponse: 풀릴 때까지 (최대 2분) 답하지 않는다 (B16-9)
    @Override
    public void read(ReadContext context, Double maxAge, TimestampsToReturn timestamps, List<ReadValueId> readValueIds) {
        holdIfFaulted();
        super.read(context, maxAge, timestamps, readValueIds);
    }

    @Override
    public void write(WriteContext context, List<WriteValue> writeValues) {
        holdIfFaulted();
        super.write(context, writeValues);
    }

    private void holdIfFaulted() {
        faults.delayResponse();
        long until = System.currentTimeMillis() + NO_RESPONSE_MAX_MS;
        while (faults.noResponse() && System.currentTimeMillis() < until) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @Override
    public void onDataItemsCreated(List<DataItem> dataItems) { subscriptionModel.onDataItemsCreated(dataItems); }

    @Override
    public void onDataItemsModified(List<DataItem> dataItems) { subscriptionModel.onDataItemsModified(dataItems); }

    @Override
    public void onDataItemsDeleted(List<DataItem> dataItems) { subscriptionModel.onDataItemsDeleted(dataItems); }

    @Override
    public void onMonitoringModeChanged(List<MonitoredItem> monitoredItems) { subscriptionModel.onMonitoringModeChanged(monitoredItems); }
}

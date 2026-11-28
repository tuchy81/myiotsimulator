package com.myiot.hub.common;

import com.myiot.hub.asset.AssetService;
import com.myiot.hub.command.CommandService;
import com.myiot.hub.registry.RegistryService;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** HUB_SEED=true일 때 기본 사이트·엣지·자산·바인딩을 만든다 (05 §2.6). 이미 있으면 건너뛴다. */
@Component
public class SeedRunner implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(SeedRunner.class);
    private final HubProperties props;
    private final JdbcTemplate jdbc;
    private final RegistryService registry;
    private final AssetService assets;
    private final CommandService commands;

    public SeedRunner(HubProperties props, JdbcTemplate jdbc, RegistryService registry, AssetService assets, CommandService commands) {
        this.props = props;
        this.jdbc = jdbc;
        this.registry = registry;
        this.assets = assets;
        this.commands = commands;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (props.seed() == null || !props.seed().enabled()) return;
        String site = props.seed().site(), edge = props.seed().edge();
        if (!exists("select 1 from site where site_code = ?", site)) {
            registry.createSite(site, "울산 P03 (seed)", props.seed().brokerEndpoint());
            log.info("seed: site {}", site);
        } else {
            registry.provision(site);
        }
        if (!exists("select 1 from edge_node where edge_node_id = ?", edge)) registry.createEdge(edge, site, "용접 라인 2 엣지 (seed)");
        if (!exists("select 1 from device where edge_node_id = ? and device_id = 'PLC-03'", edge)) registry.createDevice(edge, "PLC-03", "modbus-tcp", "용접 로봇 PLC");
        if (!exists("select 1 from device where edge_node_id = ? and device_id = 'OPC-01'", edge)) registry.createDevice(edge, "OPC-01", "opcua", "라인 환경 센서 (OPC UA)");

        if (!exists("select 1 from asset where asset_id = 'AST-000731'")) {
            assets.createAsset("AST-000731", "용접 로봇 07", site, "hull-assembly", "weld-line-2", "robot-07");
        }
        if (!exists("select 1 from asset where asset_id = 'AST-000732'")) {
            assets.createAsset("AST-000732", "용접 라인 2 환경 센서", site, "hull-assembly", "weld-line-2", "env-sensor-01");
        }
        record M(String id, String uns, String type, String unit, String kind) {}
        for (M m : List.of(new M("WELD_CURRENT", "current", "float", "A", "state"),
                new M("WELD_VOLTAGE", "voltage", "float", "V", "state"),
                new M("RUN_STATE", "run-state", "enum", null, "state"),
                new M("SEQ_COUNTER", "seq-counter", "int", "count", "state"),
                new M("LINE_TEMP", "temperature", "float", "degC", "state"))) {
            if (!exists("select 1 from std_metric where metric_id = ?", m.id())) assets.upsertMetric(m.id(), m.uns(), m.type(), m.unit(), m.kind());
        }
        Instant from = Instant.parse("2026-01-01T00:00:00Z");
        bind(edge, "PLC-03", "weld/current", "AST-000731", "WELD_CURRENT", from);
        bind(edge, "PLC-03", "weld/voltage", "AST-000731", "WELD_VOLTAGE", from);
        bind(edge, "PLC-03", "run/state", "AST-000731", "RUN_STATE", from);
        bind(edge, "PLC-03", "counter/seq", "AST-000731", "SEQ_COUNTER", from);
        bind(edge, "OPC-01", "line/temp", "AST-000732", "LINE_TEMP", from);
        // OPC-01/line/pressure는 일부러 바인딩하지 않는다 (DLQ E_UNMAPPED 데모)
        if (!exists("select 1 from write_policy where asset_id = 'AST-000731' and metric_id = 'WELD_CURRENT'")) {
            commands.upsertWritePolicy("AST-000731", "WELD_CURRENT", 200.0, 300.0, true);
        }
        log.info("seed complete for {}/{}", site, edge);
    }

    private void bind(String edge, String device, String metric, String asset, String metricId, Instant from) {
        if (!exists("select 1 from metric_binding where edge_node_id = ? and device_id = ? and source_metric = ?", edge, device, metric)) {
            assets.createBinding(edge, device, metric, asset, metricId, 1.0, 0.0, from, null);
        }
    }

    private boolean exists(String sql, Object... args) {
        return !jdbc.queryForList(sql, args).isEmpty();
    }
}

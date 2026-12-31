package com.myiot.edge.cmd;

import com.myiot.contracts.Json;
import com.myiot.contracts.Topics;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.payload.CmdAlive;
import com.myiot.contracts.tls.CertIdentity;
import com.myiot.edge.cmd.plc.CmdField;
import com.myiot.edge.cmd.plc.Handshake;
import com.myiot.edge.cmd.plc.ModbusPlcLink;
import com.myiot.edge.cmd.plc.OpcUaPlcLink;
import com.myiot.edge.cmd.plc.PlcLink;
import com.myiot.edge.common.ConnectorFiles;
import com.myiot.edge.common.EdgeVersion;
import com.myiot.edge.common.InternalApi;
import com.myiot.edge.common.LocalBus;
import com.myiot.edge.common.driver.WriteRoute;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * C04 실행부 (스펙 03 §8). 명령 영역이 있는 내장 경로 장치마다 PLC 연결을 유지하고 HB_EDGE를 1초마다 올린다.
 * local/v1/cmd/req를 받아 {@link CommandProcessor}에 넘기고 ACK를 local/v1/cmd/ack로 낸다.
 * 쓰기 대행 장치(B05, INTERFACES §1.5)는 PLC에 직접 붙지 않는다: local/v1/cmd/alive를 1초마다(QoS 0) 내고,
 * local/v1/raw/+로 최근 수집값을, local/v1/cmd/result/+로 드라이버 결과를 받는다. HB_EDGE는 드라이버가 올린다.
 */
@Component("ready")
public class CmdRuntime implements HealthIndicator {
    private static final Logger log = LoggerFactory.getLogger(CmdRuntime.class);

    /** 장치 하나의 PLC 연결과 하트비트. 끊기면 다음 하트비트 때 다시 붙는다. */
    static final class DeviceLink {
        final EdgeConfig.Device cfg;
        volatile PlcLink link;
        int hb;

        DeviceLink(EdgeConfig.Device cfg) {
            this.cfg = cfg;
        }

        void heartbeat() {
            PlcLink l = link;
            try {
                if (l == null) {
                    l = "modbus".equals(cfg.connector()) ? new ModbusPlcLink(cfg) : new OpcUaPlcLink(cfg);
                    l.connect();
                    link = l;
                    log.info("{} command link connected ({})", cfg.deviceId(), cfg.connector());
                }
                hb = (hb + 1) & 0xFFFF;
                l.writeU16(CmdField.HB_EDGE, hb);
            } catch (Exception e) {
                if (link != null) log.warn("{} command link lost: {}", cfg.deviceId(), e.toString());
                else log.debug("{} command link connect failed: {}", cfg.deviceId(), e.toString());
                link = null;
                if (l != null) l.close();
            }
        }
    }

    @Value("${cmd.edge-cert}") String edgeCert;
    @Value("${cmd.trust-dir}") String trustDir;
    @Value("${cmd.switch-file}") String switchFile;
    @Value("${cmd.config-dir}") String configDir;
    @Value("${cmd.data-dir}") String dataDir;
    @Value("${cmd.local-bus.url}") String busUrl;
    @Value("${cmd.local-bus.user}") String busUser;
    @Value("${cmd.local-bus.password-file}") String busPasswordFile;
    @Value("${cmd.ack-timeout-ms}") long ackTimeoutMs;
    @Value("${cmd.done-timeout-ms}") long doneTimeoutMs;
    @Value("${cmd.readback-timeout-ms}") long readbackTimeoutMs;
    @Value("${cmd.collector-url-template}") String collectorUrlTemplate;

    private final MeterRegistry meters;
    private final Map<String, DeviceLink> links = new LinkedHashMap<>();
    private final Map<String, ExecutorService> deviceExec = new ConcurrentHashMap<>();
    private final ScheduledExecutorService hbExec = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "cmd-hb");
        t.setDaemon(true);
        return t;
    });
    private final LatestValues latest = new LatestValues();
    private final java.util.Set<String> proxyDevices = new java.util.LinkedHashSet<>();
    private BusDriverWrites driverWrites;
    private History history;
    private CommandProcessor processor;
    private LocalBus bus;
    private volatile boolean started;

    public CmdRuntime(MeterRegistry meters) {
        this.meters = meters;
    }

    @PostConstruct
    void start() throws Exception {
        CertIdentity id = CertIdentity.fromFile(Path.of(edgeCert)); // 실패하면 기동하지 않는다
        meters.config().commonTags("site", id.group());
        Map<String, EdgeConfig.Device> devices = new LinkedHashMap<>();
        for (EdgeConfig.Device d : ConnectorFiles.load(Path.of(configDir))) {
            if (d.command() == null) continue;
            devices.put(d.deviceId(), d);
            if (WriteRoute.builtin(d)) links.put(d.deviceId(), new DeviceLink(d));
            else proxyDevices.add(d.deviceId());
        }
        history = new History(Path.of(dataDir));
        driverWrites = new BusDriverWrites((topic, payload) -> bus.publish(topic, payload, false),
                BusDriverWrites.http(collectorUrlTemplate), System::currentTimeMillis);
        G4Verifier verifier = new G4Verifier(id.group(), id.id(), () -> TrustKeys.load(Path.of(trustDir)), devices, history,
                () -> LocalSwitch.enabled(Path.of(switchFile)));
        processor = new CommandProcessor(verifier, history,
                dev -> links.containsKey(dev) ? links.get(dev).link : null,
                ack -> bus.publish(Topics.Local.CMD_ACK, Json.write(ack), false),
                (topic, payload) -> bus.publish(topic, payload, false),
                dev -> deviceExec.computeIfAbsent(dev, k -> Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "cmd-" + k);
                    t.setDaemon(true);
                    return t;
                })),
                System::currentTimeMillis, Thread::sleep,
                new CommandProcessor.Timing(new Handshake.Timing(ackTimeoutMs, doneTimeoutMs, 50), readbackTimeoutMs, 200),
                driverWrites, latest);
        FunctionCounter.builder("iiot_cmd_received_total", processor.received, AtomicLong::get).register(meters);
        FunctionCounter.builder("iiot_cmd_rejected_total", processor.rejected, AtomicLong::get).register(meters);
        FunctionCounter.builder("iiot_cmd_verified_total", processor.verified, AtomicLong::get).register(meters);
        Gauge.builder("iiot_cmd_local_enabled", this, r -> LocalSwitch.enabled(Path.of(switchFile)) ? 1 : 0).register(meters);

        log.info("cmd-agent for {}/{}: {} command devices (write proxy {}), trust keys {}, local switch {}", id.group(), id.id(),
                devices.keySet(), proxyDevices,
                TrustKeys.load(Path.of(trustDir)).keySet(), LocalSwitch.enabled(Path.of(switchFile)) ? "enabled" : "disabled");

        // HB_EDGE: 1초마다 (스펙 03 §8.2-5). 장치마다 따로 돌려 한 PLC가 느려도 다른 장치에 영향이 없게 한다
        for (DeviceLink l : links.values()) hbExec.scheduleWithFixedDelay(l::heartbeat, 0, 1, TimeUnit.SECONDS);
        hbExec.scheduleWithFixedDelay(() -> {
            try {
                history.purge(System.currentTimeMillis());
            } catch (Exception e) {
                log.warn("history purge failed: {}", e.toString());
            }
        }, 1, 60, TimeUnit.MINUTES);

        // local/v1/cmd/alive: 1초, QoS 0 (INTERFACES §1.5). 드라이버는 3초 넘게 못 받으면 HB_EDGE를 멈춘다
        hbExec.scheduleWithFixedDelay(() -> {
            if (started) bus.publishQos0(Topics.Local.CMD_ALIVE, Json.write(new CmdAlive(System.currentTimeMillis())));
        }, 1, CmdAlive.PERIOD_MS, TimeUnit.MILLISECONDS);

        List<String> filters = proxyDevices.isEmpty() ? List.of(Topics.Local.CMD_REQ)
                : List.of(Topics.Local.CMD_REQ, Topics.Local.CMD_RESULT_ALL, Topics.Local.RAW_ALL);
        bus = new LocalBus(busUrl, busUser, busUser, LocalBus.password(busPasswordFile, ""), filters, 300, this::onMessage);
        Thread t = new Thread(() -> {
            bus.connect();
            started = true;
        }, "cmd-start");
        t.setDaemon(true);
        t.start();
    }

    private void onMessage(String topic, byte[] payload) {
        if (Topics.Local.CMD_REQ.equals(topic)) {
            processor.onRequest(new String(payload, StandardCharsets.US_ASCII));
            return;
        }
        Topics.Local.parse(topic).ifPresent(t -> {
            if ("cmd/result".equals(t.kind())) driverWrites.onResult(topic, payload);
            else if ("raw".equals(t.kind()) && proxyDevices.contains(t.deviceId())) latest.onRaw(t.deviceId(), payload, System.currentTimeMillis());
        });
    }

    @Override
    public Health health() {
        boolean ok = started && bus.isConnected();
        Map<String, Boolean> plc = new LinkedHashMap<>();
        links.forEach((k, v) -> plc.put(k, v.link != null));
        return (ok ? Health.up() : Health.down()).withDetail("plcLinks", plc).withDetail("writeProxy", proxyDevices)
                .withDetail("localSwitch", LocalSwitch.enabled(Path.of(switchFile))).build();
    }

    public CmdStatus stats() {
        return new CmdStatus(EdgeVersion.VERSION, LocalSwitch.enabled(Path.of(switchFile)),
                processor.received.get(), processor.rejected.get(), processor.verified.get(), processor.last(), proxyDevices.size());
    }

    public List<Map<String, Object>> history(int limit) throws Exception {
        return history.recent(limit);
    }

    @PreDestroy
    void stop() throws Exception {
        hbExec.shutdownNow();
        deviceExec.values().forEach(ExecutorService::shutdownNow);
        links.values().forEach(l -> {
            if (l.link != null) l.link.close();
        });
        if (bus != null) bus.close();
        if (history != null) history.close();
    }
}

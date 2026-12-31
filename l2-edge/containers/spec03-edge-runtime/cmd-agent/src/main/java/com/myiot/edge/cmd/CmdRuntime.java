package com.myiot.edge.cmd;

import com.myiot.contracts.Json;
import com.myiot.contracts.Topics;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.tls.CertIdentity;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.common.ConnectorFiles;
import com.myiot.edge.common.LocalBus;
import com.myiot.edge.linkhost.LinkHandshake;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * C04 실행부 (스펙 03 §8, B16-4 C04 3.0.0). 프로토콜 코드가 없다: 시작 때 {@code CMD_LINKS}의 명령 링크 팩을 격리 클래스 로더로 올리고
 * ({@link LinkRegistry}), 명령 영역이 있는 장치마다 command.link 팩토리로 링크를 만들어 연결을 유지하며 HB_EDGE를 1초마다 올린다.
 * local/v1/cmd/req를 받아 {@link CommandProcessor}에 넘기고 ACK를 local/v1/cmd/ack로 낸다. local/v1/raw/+는 사전조건 현재값용이다.
 * 쓰기 대행 토픽(cmd/write·cmd/result·cmd/alive)은 없다 (B16-4 D-2).
 */
@Component("ready")
public class CmdRuntime implements HealthIndicator {
    private static final Logger log = LoggerFactory.getLogger(CmdRuntime.class);

    @Value("${cmd.edge-cert}") String edgeCert;
    @Value("${cmd.trust-dir}") String trustDir;
    @Value("${cmd.switch-file}") String switchFile;
    @Value("${cmd.config-dir}") String configDir;
    @Value("${cmd.data-dir}") String dataDir;
    @Value("${cmd.links:}") String linkNames;
    @Value("${cmd.links-dir:/opt/iiot/cmdlinks}") String linksDir;
    @Value("${cmd.local-bus.url}") String busUrl;
    @Value("${cmd.local-bus.user}") String busUser;
    @Value("${cmd.local-bus.password-file}") String busPasswordFile;
    @Value("${cmd.ack-timeout-ms}") long ackTimeoutMs;
    @Value("${cmd.done-timeout-ms}") long doneTimeoutMs;
    @Value("${cmd.readback-timeout-ms}") long readbackTimeoutMs;

    private final MeterRegistry meters;
    private final Map<String, DeviceLink> links = new LinkedHashMap<>();
    private final Map<String, ExecutorService> deviceExec = new ConcurrentHashMap<>();
    private final ScheduledExecutorService hbExec = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "cmd-hb");
        t.setDaemon(true);
        return t;
    });
    private final LatestValues latest = new LatestValues();
    private LinkRegistry registry;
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
        registry = LinkRegistry.load(Path.of(linksDir), LinkRegistry.names(linkNames), CmdVersion.VERSION);
        Map<String, EdgeConfig.Device> devices = new LinkedHashMap<>();
        Path work = Path.of(dataDir).resolve("links");
        for (EdgeConfig.Device d : ConnectorFiles.load(Path.of(configDir))) {
            if (d.command() == null) continue;
            devices.put(d.deviceId(), d);
            LinkRegistry.Entry e = registry.get(d.command().link());
            if (e == null) log.error("{}: command link {} is not loaded (CMD_LINKS={}) — its commands will be rejected E_PLC_TIMEOUT",
                    d.deviceId(), d.command().link(), linkNames);
            links.put(d.deviceId(), new DeviceLink(d, e, work.resolve(d.deviceId())));
        }
        history = new History(Path.of(dataDir));
        G4Verifier verifier = new G4Verifier(id.group(), id.id(), () -> TrustKeys.load(Path.of(trustDir)), devices, history,
                () -> LocalSwitch.enabled(Path.of(switchFile)));
        processor = new CommandProcessor(verifier, history,
                new CommandProcessor.Links() {
                    @Override
                    public CommandLink connected(String dev) {
                        DeviceLink l = links.get(dev);
                        return l == null ? null : l.current();
                    }

                    @Override
                    public void failed(String dev, Exception e) {
                        DeviceLink l = links.get(dev);
                        if (l != null) l.drop(e);
                    }
                },
                ack -> bus.publish(Topics.Local.CMD_ACK, Json.write(ack), false),
                dev -> deviceExec.computeIfAbsent(dev, k -> Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "cmd-" + k);
                    t.setDaemon(true);
                    return t;
                })),
                System::currentTimeMillis, Thread::sleep,
                new CommandProcessor.Timing(new LinkHandshake.Timing(ackTimeoutMs, doneTimeoutMs, 50), readbackTimeoutMs, 200),
                latest);
        FunctionCounter.builder("iiot_cmd_received_total", processor.received, AtomicLong::get).register(meters);
        FunctionCounter.builder("iiot_cmd_rejected_total", processor.rejected, AtomicLong::get).register(meters);
        FunctionCounter.builder("iiot_cmd_verified_total", processor.verified, AtomicLong::get).register(meters);
        Gauge.builder("iiot_cmd_local_enabled", this, r -> LocalSwitch.enabled(Path.of(switchFile)) ? 1 : 0).register(meters);
        Gauge.builder("iiot_cmd_links_connected", this, r -> links.values().stream().filter(DeviceLink::connected).count()).register(meters);

        log.info("cmd-agent {} for {}/{}: command devices {}, links loaded {} failed {}, trust keys {}, local switch {}", CmdVersion.VERSION,
                id.group(), id.id(), devices.keySet(), registry.loaded().keySet(), registry.failed().keySet(),
                TrustKeys.load(Path.of(trustDir)).keySet(), LocalSwitch.enabled(Path.of(switchFile)) ? "enabled" : "disabled");

        // HB_EDGE: 1초마다 (스펙 03 §8.2-5). 장치마다 따로 돌려 한 PLC가 느려도 다른 장치에 영향이 없게 한다
        for (DeviceLink l : links.values()) if (l.entry != null) hbExec.scheduleWithFixedDelay(l::heartbeat, 0, 1, TimeUnit.SECONDS);
        hbExec.scheduleWithFixedDelay(() -> {
            try {
                history.purge(System.currentTimeMillis());
            } catch (Exception e) {
                log.warn("history purge failed: {}", e.toString());
            }
        }, 1, 60, TimeUnit.MINUTES);

        List<String> filters = devices.isEmpty() ? List.of(Topics.Local.CMD_REQ) : List.of(Topics.Local.CMD_REQ, Topics.Local.RAW_ALL);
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
            if ("raw".equals(t.kind()) && links.containsKey(t.deviceId())) latest.onRaw(t.deviceId(), payload, System.currentTimeMillis());
        });
    }

    /** 헬스: 로컬 버스 연결 + CMD_LINKS의 링크가 모두 올라왔는가 (C15 헬스 게이트, B16-4 롤백). PLC 연결은 상세에만. */
    @Override
    public Health health() {
        boolean ok = started && bus.isConnected() && registry.failed().isEmpty();
        Map<String, Boolean> plc = new LinkedHashMap<>();
        links.forEach((k, v) -> plc.put(k, v.connected()));
        return (ok ? Health.up() : Health.down()).withDetail("plcLinks", plc).withDetail("linksLoaded", registry.loaded().keySet())
                .withDetail("linksFailed", registry.failed()).withDetail("localSwitch", LocalSwitch.enabled(Path.of(switchFile))).build();
    }

    public CmdStatus stats() {
        return new CmdStatus(CmdVersion.VERSION, LocalSwitch.enabled(Path.of(switchFile)),
                processor.received.get(), processor.rejected.get(), processor.verified.get(), processor.last(), linkStats(registry, links));
    }

    /** /internal/stats links: [{name, version, devices: [{deviceId, connected, reason, errCnt}]}] (INTERFACES-v2.3 §4). */
    static List<CmdStatus.Link> linkStats(LinkRegistry registry, Map<String, DeviceLink> links) {
        Set<String> names = new LinkedHashSet<>(registry.loaded().keySet());
        names.addAll(registry.failed().keySet());
        for (DeviceLink l : links.values()) if (l.linkName() != null) names.add(l.linkName());
        List<CmdStatus.Link> out = new ArrayList<>();
        for (String n : names) {
            LinkRegistry.Entry e = registry.get(n);
            List<CmdStatus.Device> devs = new ArrayList<>();
            for (DeviceLink l : links.values()) if (n.equals(l.linkName()))
                devs.add(new CmdStatus.Device(l.cfg.deviceId(), l.connected(), l.reason(), l.errCnt.get()));
            String err = e != null ? null : registry.failed().getOrDefault(n, "not in CMD_LINKS");
            out.add(new CmdStatus.Link(n, e == null ? null : e.version(), e != null, err, devs));
        }
        return out;
    }

    public List<Map<String, Object>> history(int limit) throws Exception {
        return history.recent(limit);
    }

    @PreDestroy
    void stop() throws Exception {
        hbExec.shutdownNow();
        deviceExec.values().forEach(ExecutorService::shutdownNow);
        links.values().forEach(DeviceLink::close);
        if (registry != null) registry.close();
        if (bus != null) bus.close();
        if (history != null) history.close();
    }
}

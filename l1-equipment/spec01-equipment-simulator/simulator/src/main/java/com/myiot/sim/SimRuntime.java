package com.myiot.sim;

import com.myiot.sim.command.CommandLogEntry;
import com.myiot.sim.config.SimConfig;
import com.myiot.sim.engine.SignalEngine;
import com.myiot.sim.engine.VirtualPlc;
import com.myiot.sim.fault.FaultService;
import com.myiot.sim.modbus.ModbusTcpServer;
import com.myiot.sim.opcua.PlcOpcUaServer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 시뮬레이터 실행부: 설정 읽기, 신호 엔진 100ms 틱, 가상 PLC별 OPC UA·Modbus 서버, 접속 끊기 장애 반영, 지표.
 */
@Component
public class SimRuntime {
    private static final Logger log = LoggerFactory.getLogger(SimRuntime.class);

    /** 가상 PLC 1대의 서버 묶음. */
    public record Servers(PlcOpcUaServer opcua, ModbusTcpServer modbus) {
        public boolean listening() { return opcua.isRunning() && modbus.isRunning(); }
    }

    private final Path configPath;
    private final Path csvDir;
    private final List<String> opcuaHosts;
    private final MeterRegistry meters;

    private SimConfig config;
    private SignalEngine engine;
    private FaultService faults;
    private final Map<String, Servers> servers = new LinkedHashMap<>();
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sim-tick");
        t.setDaemon(true);
        t.setPriority(Thread.MAX_PRIORITY);
        return t;
    });
    private final ExecutorService lifecycle = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "sim-lifecycle");
        t.setDaemon(true);
        return t;
    });
    private long lastTickNano;
    private volatile long lastTickMs;
    private DistributionSummary jitterSummary;

    public SimRuntime(@Value("${sim.config}") String configPath, @Value("${sim.csv-dir}") String csvDir,
                      @Value("${sim.opcua-hosts}") String opcuaHosts, MeterRegistry meters) {
        this.configPath = Path.of(configPath);
        this.csvDir = Path.of(csvDir);
        this.opcuaHosts = Arrays.stream(opcuaHosts.split(",")).map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
        this.meters = meters;
    }

    @PostConstruct
    void start() throws Exception {
        config = SimConfig.load(configPath);
        engine = new SignalEngine(config, csvDir);
        faults = new FaultService(engine);
        faults.setOnChange(this::reconcile);
        long t0 = System.currentTimeMillis();
        engine.step(t0);
        for (VirtualPlc p : engine.plcs()) {
            Servers s = new Servers(new PlcOpcUaServer(p, opcuaHosts, p.opcuaPort), new ModbusTcpServer(p, p.modbusPort));
            s.opcua().start();
            s.modbus().start();
            servers.put(p.deviceId, s);
            p.setCommandListener(this::countCommand);
            Gauge.builder("sim_clients", s, x -> x.opcua().sessions()).tag("plc", p.deviceId).tag("protocol", "opcua")
                    .description("접속 중인 클라이언트 수").register(meters);
            Gauge.builder("sim_clients", s, x -> x.modbus().connections()).tag("plc", p.deviceId).tag("protocol", "modbus")
                    .description("접속 중인 클라이언트 수").register(meters);
            log.info("가상 PLC {} ({}): OPC UA {} ns={}, Modbus {}, 태그 {}개, 명령 영역 {} / HR {}",
                    p.deviceId, p.template, s.opcua().endpoint(), p.namespaceIndex, p.modbusPort, p.tagCount(), p.commandBase, p.commandModbusBase);
        }
        Gauge.builder("sim_plcs", engine, e -> e.plcs().size()).description("가상 PLC 수").register(meters);
        Gauge.builder("sim_tags", engine, SignalEngine::totalTags).description("태그 수").register(meters);
        Gauge.builder("sim_tick_jitter_p95_ms", engine, SignalEngine::jitterP95).description("최근 60초 틱 간격 오차 p95").register(meters);
        Gauge.builder("sim_faults_active", faults, f -> f.list().size()).description("진행 중인 장애 주입 수").register(meters);
        jitterSummary = DistributionSummary.builder("sim_tick_jitter_ms").description("틱 간격 오차(ms)")
                .publishPercentiles(0.5, 0.95, 0.99).register(meters);
        ticker.scheduleAtFixedRate(this::tick, 100, 100, TimeUnit.MILLISECONDS);
        log.info("시뮬레이터 시작: 가상 PLC {}대, 태그 {}개, seed {} ({}ms)", engine.plcs().size(), engine.totalTags(), engine.seed(),
                System.currentTimeMillis() - t0);
    }

    private void tick() {
        try {
            long n = System.nanoTime();
            if (lastTickNano != 0) {
                double j = Math.abs((n - lastTickNano) / 1e6 - 100.0);
                engine.recordJitter(j);
                jitterSummary.record(j);
            }
            lastTickNano = n;
            long now = System.currentTimeMillis();
            engine.step(now);
            faults.expire(now);
            lastTickMs = now;
        } catch (Throwable t) {
            log.error("틱 오류", t);
        }
    }

    private void countCommand(CommandLogEntry e) {
        Counter.builder("sim_commands_total").tag("plc", e.plc).tag("verdict", e.verdict).register(meters).increment();
    }

    /** 접속 끊기 장애 상태에 맞춰 서버를 닫거나 다시 연다 (스펙 01 §5 disconnect). */
    public void reconcile() {
        lifecycle.submit(() -> {
            for (VirtualPlc p : engine.plcs()) {
                Servers s = servers.get(p.deviceId);
                if (s == null) continue;
                try {
                    if (p.isDisconnected() && (s.opcua().isRunning() || s.modbus().isRunning())) {
                        s.modbus().stop();
                        s.opcua().stop();
                        log.warn("{}: 접속 끊기 장애 시작 (OPC UA·Modbus 닫음)", p.deviceId);
                    } else if (!p.isDisconnected() && !s.listening()) {
                        s.opcua().start();
                        s.modbus().start();
                        log.info("{}: 접속 복귀 (OPC UA·Modbus 다시 엶)", p.deviceId);
                    }
                } catch (Exception e) {
                    log.error("{}: 서버 전환 실패: {}", p.deviceId, e.toString());
                }
            }
        });
    }

    @PreDestroy
    void stop() {
        ticker.shutdownNow();
        lifecycle.shutdownNow();
        for (Servers s : servers.values()) {
            s.modbus().stop();
            s.opcua().stop();
        }
    }

    public SimConfig config() { return config; }

    public SignalEngine engine() { return engine; }

    public FaultService faults() { return faults; }

    public Servers servers(String deviceId) { return servers.get(deviceId); }

    public boolean listening(String deviceId) {
        Servers s = servers.get(deviceId);
        return s != null && s.listening();
    }

    public Path csvDir() { return csvDir; }

    /** 마지막 틱 이후 지난 시간(ms). 헬스 판정에 쓴다. */
    public long sinceLastTickMs() { return lastTickMs == 0 ? 0 : System.currentTimeMillis() - lastTickMs; }
}

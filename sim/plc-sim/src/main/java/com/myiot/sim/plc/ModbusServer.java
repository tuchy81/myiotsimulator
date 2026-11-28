package com.myiot.sim.plc;

import com.ghgande.j2mod.modbus.slave.ModbusSlave;
import com.ghgande.j2mod.modbus.slave.ModbusSlaveFactory;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Modbus TCP 서버 + 100ms 주기 파형 갱신 + 연결 끊기 장애 처리. */
@Component
public class ModbusServer {
    private static final Logger log = LoggerFactory.getLogger(ModbusServer.class);
    private static final int MAX_REGISTERS = 5000;

    private final Faults faults = new Faults();
    // 시간 기준은 단조 시계(nanoTime). 호스트 시계가 뛰어도(WSL2 등) counter가 +1/초를 유지한다.
    // 기동 시점의 벽시계 초 경계에 위상을 맞춰, 수집기의 "초 경계 + 500ms" 폴링과 겹치지 않게 한다.
    private final long startNano = System.nanoTime();
    private final double startPhase = (System.currentTimeMillis() % 1000) / 1000.0;
    private final List<Binding> bindings = new ArrayList<>();
    private final List<SimProcessImage> images = new ArrayList<>();
    private final Path configPath;
    private SimConfig config;
    private ModbusSlave slave;

    record Binding(SimProcessImage image, Address addr, SimConfig.Reg reg) {}

    public ModbusServer(@Value("${plcsim.config}") String configPath) {
        this.configPath = Path.of(configPath);
    }

    public Faults faults() {
        return faults;
    }

    @PostConstruct
    void start() throws Exception {
        config = SimConfig.load(configPath);
        for (SimConfig.Unit u : config.units()) {
            int size = 0;
            for (SimConfig.Reg r : u.registers()) size = Math.max(size, Address.parse(r.address()).offset() + Address.words(r.type()));
            if (size > MAX_REGISTERS) throw new IllegalStateException("unit " + u.unitId() + " needs " + size + " > " + MAX_REGISTERS + " registers");
            SimProcessImage img = new SimProcessImage(u.unitId(), faults, Math.max(size, 1));
            images.add(img);
            for (SimConfig.Reg r : u.registers()) bindings.add(new Binding(img, Address.parse(r.address()), r));
        }
        update();
        open();
        log.info("plc-sim listening on {} with {} units, {} registers", config.port(), images.size(), bindings.size());
    }

    private synchronized void open() throws Exception {
        slave = ModbusSlaveFactory.createTCPSlave(config.port(), 8);
        for (SimProcessImage img : images) slave.addProcessImage(img.getUnitID(), img);
        slave.open();
    }

    private synchronized void close() {
        if (slave != null) {
            ModbusSlaveFactory.close(slave);
            slave = null;
        }
    }

    /** disconnectSec 동안 리스너를 닫아 기존·신규 연결을 모두 끊는다. */
    public synchronized void disconnectFor(long seconds) {
        faults.disconnectedUntil = System.currentTimeMillis() + seconds * 1000;
        close();
        log.warn("fault: Modbus listener closed for {}s", seconds);
    }

    @Scheduled(fixedRate = 100)
    void tick() {
        update();
        if (slave == null && System.currentTimeMillis() >= faults.disconnectedUntil) {
            try {
                open();
                log.info("fault cleared: Modbus listener reopened");
            } catch (Exception e) {
                log.warn("reopen failed: {}", e.toString());
            }
        }
    }

    private void update() {
        double t = (System.nanoTime() - startNano) / 1e9 + startPhase;
        for (Binding b : bindings) {
            double v = Signals.eval(b.reg().signal(), t);
            b.image().write(b.addr().table(), b.addr().offset(), Codec.encode(b.reg().type(), v, b.reg().byteOrder()));
        }
    }

    @PreDestroy
    void stop() {
        close();
    }
}

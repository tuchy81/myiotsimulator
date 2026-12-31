package com.myiot.sim.modbus;

import com.myiot.sim.engine.VirtualPlc;
import com.myiot.sim.protocol.ProtocolContext;
import com.myiot.sim.protocol.ProtocolFaults;
import com.myiot.sim.protocol.ProtocolServer;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 가상 PLC 1대의 Modbus TCP 서버 (스펙 00 §3.2, 스펙 01 §2).
 * holding register만 다룬다: FC03·FC04 읽기, FC06·FC16 쓰기. unit id는 가리지 않는다.
 * 접속 수 집계, 접속 끊기·응답 지연 장애를 직접 다루려고 MBAP 처리를 작게 구현했다.
 * 프로토콜 서버 SPI 이름은 {@code modbus} ({@link ModbusProtocolFactory}, B16-9).
 */
public final class ModbusTcpServer implements ProtocolServer {
    private static final Logger log = LoggerFactory.getLogger(ModbusTcpServer.class);

    private final VirtualPlc plc;
    private final int port;
    private final ProtocolFaults faults;
    private final String host;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private volatile ServerSocket server;

    public ModbusTcpServer(VirtualPlc plc, int port) {
        this(plc, port, ProtocolFaults.of(plc), "");
    }

    public ModbusTcpServer(ProtocolContext ctx) {
        this(ctx.plc(), ctx.port(), ctx.faults(), ctx.advertisedHosts().isEmpty() ? "" : ctx.advertisedHosts().get(0));
    }

    private ModbusTcpServer(VirtualPlc plc, int port, ProtocolFaults faults, String host) {
        this.plc = plc;
        this.port = port;
        this.faults = faults;
        this.host = host;
    }

    @Override
    public synchronized void start() throws IOException {
        if (server != null) return;
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress(port), 50);
        server = s;
        Thread.ofVirtual().name("modbus-accept-" + plc.deviceId).start(() -> acceptLoop(s));
    }

    /** 리스너를 닫고 붙어 있는 접속도 모두 끊는다 (disconnect 장애). */
    public synchronized void stop() {
        ServerSocket s = server;
        server = null;
        if (s != null) try { s.close(); } catch (IOException ignore) { }
        for (Socket c : clients) try { c.close(); } catch (IOException ignore) { }
        clients.clear();
    }

    @Override
    public void close() { stop(); }

    @Override
    public boolean isRunning() { return server != null; }

    public int port() { return server != null ? server.getLocalPort() : port; }

    public int connections() { return clients.size(); }

    @Override
    public int clients() { return connections(); }

    @Override
    public String endpoint() { return "modbus-tcp://" + host + ":" + port(); }

    private void acceptLoop(ServerSocket s) {
        while (!s.isClosed()) {
            try {
                Socket c = s.accept();
                c.setTcpNoDelay(true);
                clients.add(c);
                if (server != s) { c.close(); clients.remove(c); continue; }
                Thread.ofVirtual().name("modbus-conn-" + plc.deviceId).start(() -> serve(c));
            } catch (IOException e) {
                if (!s.isClosed()) log.warn("{} Modbus accept 오류: {}", plc.deviceId, e.toString());
            }
        }
    }

    private void serve(Socket c) {
        try (c) {
            DataInputStream in = new DataInputStream(c.getInputStream());
            OutputStream out = c.getOutputStream();
            while (true) {
                int tx = in.readUnsignedShort();
                int proto = in.readUnsignedShort();
                int len = in.readUnsignedShort();
                if (proto != 0 || len < 2 || len > 254) break;
                int unit = in.readUnsignedByte();
                byte[] pdu = new byte[len - 1];
                in.readFully(pdu);
                if (faults.dropResponse()) continue;   // slow 지연 뒤, noResponse면 답하지 않는다
                byte[] resp = handle(pdu);
                byte[] frame = new byte[7 + resp.length];
                frame[0] = (byte) (tx >> 8);
                frame[1] = (byte) tx;
                frame[4] = (byte) ((resp.length + 1) >> 8);
                frame[5] = (byte) (resp.length + 1);
                frame[6] = (byte) unit;
                System.arraycopy(resp, 0, frame, 7, resp.length);
                out.write(frame);
                out.flush();
            }
        } catch (IOException ignore) {
            // 상대가 끊었거나 stop()
        } finally {
            clients.remove(c);
        }
    }

    /** PDU 하나를 처리한다. 시험에서 직접 부를 수 있다. */
    byte[] handle(byte[] pdu) {
        int fc = pdu[0] & 0xFF;
        try {
            long now = System.currentTimeMillis();
            switch (fc) {
                case 3, 4 -> {
                    if (pdu.length != 5) return exception(fc, 3);
                    int addr = u16(pdu, 1), qty = u16(pdu, 3);
                    if (qty < 1 || qty > 125) return exception(fc, 3);
                    int[] words = plc.readHolding(addr, qty, now);
                    byte[] r = new byte[2 + qty * 2];
                    r[0] = (byte) fc;
                    r[1] = (byte) (qty * 2);
                    for (int i = 0; i < qty; i++) {
                        r[2 + 2 * i] = (byte) (words[i] >> 8);
                        r[3 + 2 * i] = (byte) words[i];
                    }
                    return r;
                }
                case 6 -> {
                    if (pdu.length != 5) return exception(fc, 3);
                    plc.writeHolding(u16(pdu, 1), new int[] {u16(pdu, 3)}, now);
                    return pdu.clone();
                }
                case 16 -> {
                    if (pdu.length < 6) return exception(fc, 3);
                    int addr = u16(pdu, 1), qty = u16(pdu, 3), bc = pdu[5] & 0xFF;
                    if (qty < 1 || qty > 123 || bc != qty * 2 || pdu.length != 6 + bc) return exception(fc, 3);
                    int[] words = new int[qty];
                    for (int i = 0; i < qty; i++) words[i] = u16(pdu, 6 + 2 * i);
                    plc.writeHolding(addr, words, now);
                    return new byte[] {(byte) fc, pdu[1], pdu[2], pdu[3], pdu[4]};
                }
                default -> {
                    return exception(fc, 1);       // 지원하지 않는 기능
                }
            }
        } catch (VirtualPlc.IllegalAddress e) {
            return exception(fc, 2);
        } catch (RuntimeException e) {
            log.warn("{} Modbus 처리 오류: {}", plc.deviceId, e.toString());
            return exception(fc, 4);
        }
    }

    private static byte[] exception(int fc, int code) { return new byte[] {(byte) (fc | 0x80), (byte) code}; }

    private static int u16(byte[] b, int off) { return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF); }
}

package com.myiot.sim.protocol.demo;

import com.myiot.sim.engine.TagSnapshot;
import com.myiot.sim.engine.VirtualPlc;
import com.myiot.sim.protocol.CommandAreaAccess;
import com.myiot.sim.protocol.ProtocolContext;
import com.myiot.sim.protocol.ProtocolServer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code demo} 프로토콜 서버: 한 줄 요청, 한 줄 응답 (UTF-8, 줄끝 \n).
 * <pre>
 * PING                 → PONG
 * TAGS                 → OK 이름1\t이름2…
 * FIELDS               → OK HB_EDGE\tHB_PLC…  (명령 영역 필드)
 * GET 이름             → OK 값 품질 SourceTimestamp(ms)      태그
 *                      → OK 값                               명령 영역 필드 (HB_EDGE … CMD_RESULT)
 * SET 이름 값          → OK                                  명령 영역 필드는 W 항목만. 태그는 값 직접 지정
 * QUIT                 → BYE (접속 닫음)
 * 오류                  → ERR 이유
 * </pre>
 * 이름에 공백이 없다고 본다. 장애: slow는 응답 전 지연, noResponse는 응답을 버린다, disconnect는 실행부가 close().
 */
public final class DemoTextServer implements ProtocolServer {
    private static final Logger log = LoggerFactory.getLogger(DemoTextServer.class);

    private final ProtocolContext ctx;
    private final VirtualPlc plc;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private volatile ServerSocket server;

    public DemoTextServer(ProtocolContext ctx) {
        this.ctx = ctx;
        this.plc = ctx.plc();
    }

    @Override
    public synchronized void start() throws IOException {
        if (server != null) return;
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress(ctx.port()), 50);
        server = s;
        Thread.ofVirtual().name("demo-accept-" + plc.deviceId).start(() -> acceptLoop(s));
    }

    @Override
    public synchronized void close() {
        ServerSocket s = server;
        server = null;
        if (s != null) try { s.close(); } catch (IOException ignore) { }
        for (Socket c : clients) try { c.close(); } catch (IOException ignore) { }
        clients.clear();
    }

    @Override public boolean isRunning() { return server != null; }

    @Override public int clients() { return clients.size(); }

    /** 실제로 연 포트 (port 0이면 OS가 고른 번호). */
    public int port() {
        ServerSocket s = server;
        return s != null ? s.getLocalPort() : ctx.port();
    }

    @Override
    public String endpoint() {
        String host = ctx.advertisedHosts().isEmpty() ? "" : ctx.advertisedHosts().get(0);
        return "demo://" + host + ":" + port();
    }

    private void acceptLoop(ServerSocket s) {
        while (!s.isClosed()) {
            try {
                Socket c = s.accept();
                clients.add(c);
                if (server != s) { c.close(); clients.remove(c); continue; }
                Thread.ofVirtual().name("demo-conn-" + plc.deviceId).start(() -> serve(c));
            } catch (IOException e) {
                if (!s.isClosed()) log.warn("{} demo accept 오류: {}", plc.deviceId, e.toString());
            }
        }
    }

    private void serve(Socket c) {
        try (c) {
            BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            OutputStream out = c.getOutputStream();
            String line;
            while ((line = in.readLine()) != null) {
                if (ctx.faults().dropResponse()) continue;          // slow 지연 뒤, noResponse면 답하지 않는다
                String resp = handle(line.trim());
                out.write((resp + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                if (resp.equals("BYE")) break;
            }
        } catch (IOException ignore) {
            // 상대가 끊었거나 close()
        } finally {
            clients.remove(c);
        }
    }

    /** 요청 한 줄을 처리한다. 시험에서 직접 부를 수 있다. */
    String handle(String line) {
        String[] p = line.split("\\s+");
        String op = p[0].toUpperCase();
        try {
            switch (op) {
                case "PING": return "PONG";
                case "QUIT": return "BYE";
                case "TAGS": return "OK " + String.join("\t", plc.tagNames());
                case "FIELDS": return "OK " + String.join("\t", ctx.commandArea().fields());
                case "GET": {
                    if (p.length != 2) return "ERR 사용법: GET 이름";
                    if (isField(p[1])) return "OK " + ctx.commandArea().read(p[1]);
                    TagSnapshot s = plc.read(p[1]);
                    if (s == null) return "ERR 태그가 없다: " + p[1];
                    return "OK " + s.value() + " " + s.quality().name() + " " + s.sourceTsMs();
                }
                case "SET": {
                    if (p.length != 3) return "ERR 사용법: SET 이름 값";
                    if (isField(p[1])) ctx.commandArea().write(p[1], p[2]);
                    else plc.setManual(p[1], p[2], System.currentTimeMillis());
                    return "OK";
                }
                default: return "ERR 모르는 명령: " + op;
            }
        } catch (CommandAreaAccess.NotWritable e) {
            return "ERR 읽기 전용: " + p[1];
        } catch (RuntimeException e) {
            return "ERR " + e.getMessage();
        }
    }

    private static boolean isField(String name) {
        try {
            CommandAreaAccess.field(name);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}

package com.myiot.edge.health;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.payload.EdgeStatus;
import com.myiot.edge.common.CollectorApi;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * 상태 파일 {@code /run/iiot/status/edge-status.json} (B14 (8), INTERFACES §2, 계약 EdgeStatus). C15는 edge-internal에 붙지 않으므로
 * C05가 이미 모으는 값을 5초마다 파일로 내려 준다. 업링크·명령 응답은 JSON으로 읽어 없는 필드는 기본값으로 둔다
 * (B02로 업링크 /internal/stats에 필드가 늘어도, 아직 없어도 동작하게).
 */
public final class EdgeStatusBuilder {
    private EdgeStatusBuilder() {}

    /**
     * @param uplinkStats  uplink GET /internal/stats (없으면 null)
     * @param uplinkStatus uplink GET /api/uplink/status (connected, hostOnline, edgeNodeId; 없으면 null)
     * @param cmd          cmd GET /internal/stats (없으면 null)
     */
    public static EdgeStatus build(long now, JsonNode uplinkStats, JsonNode uplinkStatus, List<CollectorApi.Stats> collectors,
                                   JsonNode cmd, Long lastSysTs, Long shadowVersion) {
        EdgeStatus.Uplink up = null;
        if (uplinkStats != null || uplinkStatus != null) {
            JsonNode s = uplinkStats == null ? com.myiot.contracts.Json.MAPPER.createObjectNode() : uplinkStats;
            JsonNode st = uplinkStatus == null ? com.myiot.contracts.Json.MAPPER.createObjectNode() : uplinkStatus;
            up = new EdgeStatus.Uplink(
                    bool(s, "brokerConnected", bool(st, "connected", false)),
                    bool(s, "hostStateOnline", bool(st, "hostOnline", false)),
                    text(s, "journalState", text(st, "state", null)),
                    lng(s, "backlogRows", lng(s, "journalUnsent", 0L)),
                    lng(s, "oldestAgeS", lng(s, "bufferOldestAgeS", 0L)),
                    lng(s, "bufferBytes", 0L),
                    dbl(s, "bufferRemainH", 0.0),
                    lng(s, "droppedTotal", lng(s, "bufferDroppedTotal", 0L)),
                    dbl(s, "sentPerSec", 0.0),
                    lng(s, "lastSentTs", null),
                    text(s, "uplinkMode", null),
                    lng(s, "journalUnacked", null),
                    lng(s, "journalCompleteUntilTs", null));
        }
        List<EdgeStatus.Collector> cols = new ArrayList<>();
        for (CollectorApi.Stats c : collectors) {
            List<EdgeStatus.Device> devs = new ArrayList<>();
            if (c.devices() != null) for (CollectorApi.Device d : c.devices()) {
                devs.add(new EdgeStatus.Device(d.deviceId(), d.connected(), d.reason(), d.lastCollectTs(), d.tags(), d.tagsGood(),
                        d.ratePerSec(), d.errCnt()));
            }
            cols.add(new EdgeStatus.Collector(c.service(), c.driver(), c.driverVer(), devs));
        }
        EdgeStatus.Cmd cm = null;
        if (cmd != null) {
            JsonNode l = cmd.path("last");
            EdgeStatus.Last last = l.isObject() && l.hasNonNull("commandId")
                    ? new EdgeStatus.Last(l.get("commandId").asText(), text(l, "stage", null), text(l, "reasonCode", null), l.path("ts").asLong(0))
                    : null;
            cm = new EdgeStatus.Cmd(bool(cmd, "localEnabled", false), lng(cmd, "received", 0L), lng(cmd, "verified", 0L),
                    lng(cmd, "rejected", 0L), last);
        }
        String edge = uplinkStatus == null ? null : text(uplinkStatus, "edgeNodeId", null);
        return new EdgeStatus(now, edge, up, cols, cm, new EdgeStatus.HealthInfo(lastSysTs, shadowVersion));
    }

    /** 임시 파일에 쓴 뒤 rename (읽는 쪽이 반쯤 쓴 파일을 보지 않게). */
    public static void writeAtomic(Path file, byte[] content) throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = dir.resolve("." + file.getFileName() + ".tmp");
        Files.write(tmp, content);
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean bool(JsonNode n, String k, boolean def) {
        JsonNode v = n.get(k);
        return v == null || v.isNull() ? def : v.asBoolean(def);
    }

    private static String text(JsonNode n, String k, String def) {
        JsonNode v = n.get(k);
        return v == null || v.isNull() ? def : v.asText();
    }

    private static Long lng(JsonNode n, String k, Long def) {
        JsonNode v = n.get(k);
        return v == null || v.isNull() || !v.isNumber() ? def : Long.valueOf(v.asLong());
    }

    private static double dbl(JsonNode n, String k, double def) {
        JsonNode v = n.get(k);
        return v == null || v.isNull() || !v.isNumber() ? def : v.asDouble();
    }
}

package com.myiot.kafkaconsole.records;

import com.myiot.contracts.Json;
import com.myiot.kafkaconsole.common.AuditLog;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** K7 레코드 뷰어. 조회와 내보내기 (operator 이상). */
@RestController
public class RecordController {
    private final RecordService service;
    private final AuditLog audit;

    public RecordController(RecordService service, AuditLog audit) {
        this.service = service;
        this.audit = audit;
    }

    /** from·to 는 epoch ms. 한도(500건, 1시간)를 넘으면 400 으로 거부한다. */
    @GetMapping("/api/records")
    public RecordService.Result records(@RequestParam String topic, @RequestParam(required = false) Integer partition,
                                        @RequestParam(required = false) Long offset, @RequestParam(required = false) Long from,
                                        @RequestParam(required = false) Long to, @RequestParam(required = false) String key,
                                        @RequestParam(required = false) Integer limit) {
        return service.search(service.query(topic, partition, offset, from, to, key, limit));
    }

    /** 조회 결과 내보내기. format = json | csv. 내보내기는 감사 기록에 남긴다. */
    @GetMapping("/api/records/export")
    public ResponseEntity<byte[]> export(@RequestParam String topic, @RequestParam(required = false) Integer partition,
                                         @RequestParam(required = false) Long offset, @RequestParam(required = false) Long from,
                                         @RequestParam(required = false) Long to, @RequestParam(required = false) String key,
                                         @RequestParam(required = false) Integer limit,
                                         @RequestParam(defaultValue = "json") String format) {
        RecordService.Result r = service.search(service.query(topic, partition, offset, from, to, key, limit));
        audit.ok("RECORDS_EXPORT", topic, Map.of("query", r.query(), "count", r.records().size(), "format", format));
        boolean csv = "csv".equalsIgnoreCase(format);
        byte[] body = csv ? csv(r.records()).getBytes(StandardCharsets.UTF_8) : Json.write(r);
        String name = topic.replaceAll("[^A-Za-z0-9._-]", "_") + "-" + System.currentTimeMillis() + (csv ? ".csv" : ".json");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + name + "\"")
                .contentType(csv ? new MediaType("text", "csv", StandardCharsets.UTF_8) : MediaType.APPLICATION_JSON)
                .body(body);
    }

    static String csv(List<Map<String, Object>> records) {
        StringBuilder sb = new StringBuilder("﻿topic,partition,offset,timestamp,key,msgType,seq,jid,tier,brokerRecvTs,collectDelayMs,size,format,headers,value\n");
        for (Map<String, Object> m : records) {
            for (String k : List.of("topic", "partition", "offset", "timestamp", "key", "msgType", "seq", "jid", "tier", "brokerRecvTs", "collectDelayMs", "size", "format")) {
                sb.append(cell(m.get(k))).append(',');
            }
            sb.append(cell(Json.writeString(m.get("headers")))).append(',').append(cell(Json.writeString(m.get("value")))).append('\n');
        }
        return sb.toString();
    }

    private static String cell(Object o) {
        if (o == null) return "";
        String s = String.valueOf(o);
        return s.contains(",") || s.contains("\"") || s.contains("\n") ? "\"" + s.replace("\"", "\"\"") + "\"" : s;
    }
}

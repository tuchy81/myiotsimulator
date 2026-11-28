package com.myiot.hub.ingest;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/** DLQ E_UNMAPPED 집계 (H6 미매핑 태그 목록). 메모리 보관. */
@Component
public class UnmappedTracker {
    public static final class Item {
        public final String site, edgeNodeId, deviceId, sourceMetric;
        public long count, firstSeen, lastSeen;
        public Object lastValue;
        public String unit;

        Item(String site, String edge, String device, String metric) {
            this.site = site;
            this.edgeNodeId = edge;
            this.deviceId = device;
            this.sourceMetric = metric;
        }
    }

    private final Map<String, Item> items = new ConcurrentHashMap<>();

    public void add(String site, String edge, String device, String metric, Object value, String unit) {
        Item i = items.computeIfAbsent(site + "|" + edge + "|" + device + "|" + metric, k -> new Item(site, edge, device, metric));
        synchronized (i) {
            long now = System.currentTimeMillis();
            if (i.count == 0) i.firstSeen = now;
            i.count++;
            i.lastSeen = now;
            i.lastValue = value;
            i.unit = unit;
        }
    }

    public Collection<Item> all() {
        return items.values();
    }

    public void remove(String site, String edge, String device, String metric) {
        items.remove(site + "|" + edge + "|" + device + "|" + metric);
    }
}

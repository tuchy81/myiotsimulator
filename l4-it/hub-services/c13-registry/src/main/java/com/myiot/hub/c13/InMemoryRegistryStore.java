package com.myiot.hub.c13;

import com.myiot.hub.c13.Model.AasBinding;
import com.myiot.hub.c13.Model.AssetNode;
import com.myiot.hub.c13.Model.Change;
import com.myiot.hub.c13.Model.MetricBinding;
import com.myiot.hub.c13.Model.StdMetric;
import com.myiot.hub.c13.Model.UnsPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 메모리 저장소 (단위 테스트, DB 없이 띄우는 개발 모드 hub.c13.store=memory). */
public class InMemoryRegistryStore implements RegistryStore {
    private final Map<String, AssetNode> assets = new TreeMap<>();
    private final Map<String, StdMetric> metrics = new TreeMap<>();
    private final Map<Long, MetricBinding> bindings = new TreeMap<>();
    private final Map<String, UnsPolicy> uns = new TreeMap<>();
    private final Map<String, AasBinding> aas = new TreeMap<>();
    private final List<Change> changes = new ArrayList<>();
    private long bindingSeq;

    @Override public synchronized List<AssetNode> assets() { return new ArrayList<>(assets.values()); }
    @Override public synchronized AssetNode asset(String id) { return assets.get(id); }
    @Override public synchronized void saveAsset(AssetNode a, long now, String actor) { assets.put(a.id(), a); }
    @Override public synchronized boolean deleteAsset(String id) { return assets.remove(id) != null; }
    @Override public synchronized boolean hasChildrenOrBindings(String id) {
        return assets.values().stream().anyMatch(a -> id.equals(a.parentId())) || bindings.values().stream().anyMatch(b -> b.assetId().equals(id))
                || aas.values().stream().anyMatch(b -> b.assetId().equals(id));
    }

    @Override public synchronized List<StdMetric> metrics() { return new ArrayList<>(metrics.values()); }
    @Override public synchronized StdMetric metric(String id) { return metrics.get(id); }
    @Override public synchronized void saveMetric(StdMetric m, long now, String actor) { metrics.put(m.metricId(), m); }
    @Override public synchronized boolean deleteMetric(String id) { return metrics.remove(id) != null; }
    @Override public synchronized boolean metricInUse(String id) {
        return bindings.values().stream().anyMatch(b -> b.metricId().equals(id)) || uns.containsKey(id)
                || aas.values().stream().anyMatch(b -> b.metricId().equals(id));
    }

    @Override public synchronized List<MetricBinding> bindings() { return new ArrayList<>(bindings.values()); }
    @Override public synchronized MetricBinding binding(long id) { return bindings.get(id); }
    @Override public synchronized List<MetricBinding> bindingsFor(MetricBinding b) {
        return bindings.values().stream().filter(o -> o.sameSource(b) || (o.assetId().equals(b.assetId()) && o.metricId().equals(b.metricId()))).toList();
    }
    @Override public synchronized MetricBinding saveBinding(MetricBinding b, long now, String actor) {
        MetricBinding s = b.id() == null ? b.withId(++bindingSeq) : b;
        bindings.put(s.id(), s);
        return s;
    }
    @Override public synchronized boolean deleteBinding(long id) { return bindings.remove(id) != null; }
    @Override public synchronized long countBindings() { return bindings.size(); }

    @Override public synchronized List<UnsPolicy> unsPolicies() { return new ArrayList<>(uns.values()); }
    @Override public synchronized UnsPolicy unsPolicy(String id) { return uns.get(id); }
    @Override public synchronized void saveUnsPolicy(UnsPolicy p, long now, String actor) { uns.put(p.metricId(), p); }
    @Override public synchronized boolean deleteUnsPolicy(String id) { return uns.remove(id) != null; }

    @Override public synchronized List<AasBinding> aasBindings() { return new ArrayList<>(aas.values()); }
    @Override public synchronized AasBinding aasBinding(String a, String m) { return aas.get(a + "/" + m); }
    @Override public synchronized void saveAasBinding(AasBinding b, long now, String actor) { aas.put(b.assetId() + "/" + b.metricId(), b); }
    @Override public synchronized boolean deleteAasBinding(String a, String m) { return aas.remove(a + "/" + m) != null; }

    @Override public synchronized long appendChange(long ts, String table, String op, String pk, String actor, String data) {
        long id = changes.size() + 1;
        changes.add(new Change(id, ts, table, op, pk, actor, data, null));
        return id;
    }
    @Override public synchronized List<Change> unpublishedChanges(int limit) {
        return changes.stream().filter(c -> c.publishedAt() == null).limit(limit).toList();
    }
    @Override public synchronized void markPublished(List<Long> ids, long now) {
        for (int i = 0; i < changes.size(); i++) {
            Change c = changes.get(i);
            if (ids.contains(c.id())) changes.set(i, new Change(c.id(), c.ts(), c.table(), c.op(), c.pk(), c.actor(), c.data(), now));
        }
    }
    @Override public synchronized List<Change> changesSince(long afterId, int limit) {
        return changes.stream().filter(c -> c.id() > afterId).limit(limit).toList();
    }
}

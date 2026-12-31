package com.myiot.hub.c13;

import com.myiot.contracts.Json;
import com.myiot.hub.common.RegistryChange;
import com.myiot.hub.c13.Model.AasBinding;
import com.myiot.hub.c13.Model.AssetNode;
import com.myiot.hub.c13.Model.ExportedBinding;
import com.myiot.hub.c13.Model.MetricBinding;
import com.myiot.hub.c13.Model.StdMetric;
import com.myiot.hub.c13.Model.UnsPolicy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import org.springframework.transaction.annotation.Transactional;

/**
 * C13 업무 규칙 (B09). 모든 변경은 같은 트랜잭션에서 change_log(아웃박스)에 남고, ChangePublisher 가 iiot.registry.change 로 낸다.
 * readOnly 면 사업부 읽기 전용 복제본으로 보고 변경을 거부한다 (그룹 원본 → 사업부 복제, 복제 자체는 미구현).
 */
public class RegistryService {
    private final RegistryStore store;
    private final LongSupplier clock;
    private final boolean readOnly;

    public RegistryService(RegistryStore store, LongSupplier clock, boolean readOnly) {
        this.store = store;
        this.clock = clock;
        this.readOnly = readOnly;
    }

    public RegistryStore store() { return store; }

    private void writable() {
        if (readOnly) throw new RegistryException(403, "읽기 전용 복제본입니다 (그룹 원본에서 고치세요)", List.of());
    }

    private void change(String table, String op, String pk, String actor, Object row) {
        Map<String, Object> data = row == null ? Map.of() : Json.MAPPER.convertValue(row, Json.MAPPER.getTypeFactory()
                .constructMapType(HashMap.class, String.class, Object.class));
        store.appendChange(clock.getAsLong(), table, op, pk, actor, Json.writeString(data));
    }

    // ---------- asset_node ----------

    @Transactional
    public AssetNode saveAsset(AssetNode a, String actor) {
        writable();
        List<String> e = RegistryRules.asset(a, store::asset);
        if (!e.isEmpty()) throw RegistryException.invalid(e);
        store.saveAsset(a, clock.getAsLong(), actor);
        change(RegistryChange.ASSET_NODE, RegistryChange.UPSERT, a.id(), actor, a);
        return a;
    }

    @Transactional
    public void deleteAsset(String id, String actor) {
        writable();
        AssetNode a = store.asset(id);
        if (a == null) throw RegistryException.notFound(id);
        if (store.hasChildrenOrBindings(id)) throw RegistryException.conflict("하위 노드나 바인딩이 있어 지울 수 없습니다: " + id);
        store.deleteAsset(id);
        change(RegistryChange.ASSET_NODE, RegistryChange.DELETE, id, actor, a);
    }

    // ---------- std_metric ----------

    @Transactional
    public StdMetric saveMetric(StdMetric m, String actor) {
        writable();
        List<String> e = RegistryRules.metric(m);
        if (!e.isEmpty()) throw RegistryException.invalid(e);
        store.saveMetric(m, clock.getAsLong(), actor);
        change(RegistryChange.STD_METRIC, RegistryChange.UPSERT, m.metricId(), actor, m);
        return m;
    }

    @Transactional
    public void deleteMetric(String id, String actor) {
        writable();
        StdMetric m = store.metric(id);
        if (m == null) throw RegistryException.notFound(id);
        if (store.metricInUse(id)) throw RegistryException.conflict("바인딩·UNS 정책·AAS 바인딩이 쓰고 있어 지울 수 없습니다: " + id);
        store.deleteMetric(id);
        change(RegistryChange.STD_METRIC, RegistryChange.DELETE, id, actor, m);
    }

    // ---------- metric_binding ----------

    /** 새 바인딩 또는 고치기. 등록 이벤트를 받은 C09 가 그 원천의 unmapped 를 자동 재처리한다. */
    @Transactional
    public synchronized MetricBinding saveBinding(MetricBinding b, String actor) {
        writable();
        if (b.id() != null && store.binding(b.id()) == null) throw RegistryException.notFound("binding " + b.id());
        List<String> e = RegistryRules.binding(b, store::asset, store::metric, store.bindingsFor(b));
        if (!e.isEmpty()) throw RegistryException.invalid(e);
        MetricBinding saved = store.saveBinding(b, clock.getAsLong(), actor);
        change(RegistryChange.METRIC_BINDING, RegistryChange.UPSERT, String.valueOf(saved.id()), actor, saved);
        return saved;
    }

    /** 바인딩 닫기: valid_to 를 정한다 (지우지 않고 이력으로 남긴다. 자산 이동·태그 교체 때). */
    @Transactional
    public synchronized MetricBinding closeBinding(long id, long validTo, String actor) {
        MetricBinding b = store.binding(id);
        if (b == null) throw RegistryException.notFound("binding " + id);
        return saveBinding(new MetricBinding(b.id(), b.site(), b.edgeNodeId(), b.deviceId(), b.sourceMetric(), b.assetId(), b.metricId(),
                b.unit(), b.validFrom(), validTo), actor);
    }

    @Transactional
    public synchronized void deleteBinding(long id, String actor) {
        writable();
        MetricBinding b = store.binding(id);
        if (b == null) throw RegistryException.notFound("binding " + id);
        store.deleteBinding(id);
        change(RegistryChange.METRIC_BINDING, RegistryChange.DELETE, String.valueOf(id), actor, b);
    }

    // ---------- uns_policy, aas_binding ----------

    @Transactional
    public UnsPolicy saveUnsPolicy(UnsPolicy p, String actor) {
        writable();
        List<String> e = RegistryRules.unsPolicy(p, store::metric);
        if (!e.isEmpty()) throw RegistryException.invalid(e);
        store.saveUnsPolicy(p, clock.getAsLong(), actor);
        change(RegistryChange.UNS_POLICY, RegistryChange.UPSERT, p.metricId(), actor, p);
        return p;
    }

    @Transactional
    public void deleteUnsPolicy(String metricId, String actor) {
        writable();
        UnsPolicy p = store.unsPolicy(metricId);
        if (p == null) throw RegistryException.notFound(metricId);
        store.deleteUnsPolicy(metricId);
        change(RegistryChange.UNS_POLICY, RegistryChange.DELETE, metricId, actor, p);
    }

    @Transactional
    public AasBinding saveAas(AasBinding b, String actor) {
        writable();
        List<String> e = RegistryRules.aas(b, store::asset, store::metric);
        if (!e.isEmpty()) throw RegistryException.invalid(e);
        store.saveAasBinding(b, clock.getAsLong(), actor);
        change(RegistryChange.AAS_BINDING, RegistryChange.UPSERT, b.assetId() + "/" + b.metricId(), actor, b);
        return b;
    }

    @Transactional
    public void deleteAas(String assetId, String metricId, String actor) {
        writable();
        AasBinding b = store.aasBinding(assetId, metricId);
        if (b == null) throw RegistryException.notFound(assetId + "/" + metricId);
        store.deleteAasBinding(assetId, metricId);
        change(RegistryChange.AAS_BINDING, RegistryChange.DELETE, assetId + "/" + metricId, actor, b);
    }

    // ---------- 풀어 쓴 바인딩 (C09·C16·C18 캐시 원본) ----------

    public List<ExportedBinding> export() {
        Map<String, AssetNode> assets = new HashMap<>();
        for (AssetNode a : store.assets()) assets.put(a.id(), a);
        Map<String, StdMetric> metrics = new HashMap<>();
        for (StdMetric m : store.metrics()) metrics.put(m.metricId(), m);
        Map<String, AasBinding> aas = new HashMap<>();
        for (AasBinding b : store.aasBindings()) aas.put(b.assetId() + "/" + b.metricId(), b);
        List<ExportedBinding> out = new ArrayList<>();
        for (MetricBinding b : store.bindings()) {
            StdMetric m = metrics.get(b.metricId());
            AasBinding x = aas.get(b.assetId() + "/" + b.metricId());
            out.add(new ExportedBinding(b.id(), b.site(), b.edgeNodeId(), b.deviceId(), b.sourceMetric(), b.assetId(), b.metricId(),
                    b.unit() != null && !b.unit().isBlank() ? b.unit() : m == null ? null : m.unit(), m == null ? null : m.dataType(),
                    b.validFrom(), b.validTo(), RegistryRules.unsPath(b.assetId(), m, assets::get),
                    x == null ? null : x.shellId(), x == null ? null : x.submodelIdShort(), x == null ? null : x.idShort(),
                    x == null ? null : x.semanticId()));
        }
        return out;
    }
}

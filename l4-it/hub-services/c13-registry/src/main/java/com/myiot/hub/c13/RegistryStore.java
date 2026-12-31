package com.myiot.hub.c13;

import com.myiot.hub.c13.Model.AasBinding;
import com.myiot.hub.c13.Model.AssetNode;
import com.myiot.hub.c13.Model.Change;
import com.myiot.hub.c13.Model.MetricBinding;
import com.myiot.hub.c13.Model.StdMetric;
import com.myiot.hub.c13.Model.UnsPolicy;
import java.util.List;

/** C13 저장소. 운영 구현은 PostgreSQL(JdbcRegistryStore), 단위 테스트는 메모리 구현. */
public interface RegistryStore {
    List<AssetNode> assets();
    AssetNode asset(String id);
    void saveAsset(AssetNode a, long now, String actor);
    boolean deleteAsset(String id);
    boolean hasChildrenOrBindings(String assetId);

    List<StdMetric> metrics();
    StdMetric metric(String id);
    void saveMetric(StdMetric m, long now, String actor);
    boolean deleteMetric(String id);
    boolean metricInUse(String metricId);

    List<MetricBinding> bindings();
    MetricBinding binding(long id);
    /** 같은 원천 또는 같은 자산 키의 바인딩 (겹침 검사용). */
    List<MetricBinding> bindingsFor(MetricBinding b);
    /** id 가 null 이면 새로 만들고 id 를 채워 돌려준다. */
    MetricBinding saveBinding(MetricBinding b, long now, String actor);
    boolean deleteBinding(long id);
    long countBindings();

    List<UnsPolicy> unsPolicies();
    UnsPolicy unsPolicy(String metricId);
    void saveUnsPolicy(UnsPolicy p, long now, String actor);
    boolean deleteUnsPolicy(String metricId);

    List<AasBinding> aasBindings();
    AasBinding aasBinding(String assetId, String metricId);
    void saveAasBinding(AasBinding b, long now, String actor);
    boolean deleteAasBinding(String assetId, String metricId);

    /** 변경 기록 (아웃박스). 저장과 같은 트랜잭션에서 부른다. */
    long appendChange(long ts, String table, String op, String pk, String actor, String dataJson);
    List<Change> unpublishedChanges(int limit);
    void markPublished(List<Long> ids, long now);
    List<Change> changesSince(long afterId, int limit);
}

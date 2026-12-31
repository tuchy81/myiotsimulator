package com.myiot.hub.c11;

import java.util.List;

/** 섀도 저장소 (운영 PostgreSQL, 시험은 메모리). */
public interface ShadowStore {
    record Shadow(String edgeNodeId, String site, String desired, long desiredVersion, Long desiredAt, String desiredBy, Long desiredPublishedAt,
                  String reported, Long reportedVersion, Long reportedAt) {}

    Shadow get(String edgeNodeId);

    List<Shadow> all();

    /** desired 를 바꾸고 미발행으로 표시한다. */
    void saveDesired(String edgeNodeId, String site, String desiredJson, long version, long now, String actor);

    void saveReported(String edgeNodeId, String site, String reportedJson, Long version, long now);

    List<Shadow> unpublished();

    void markPublished(String edgeNodeId, long version, long now);
}

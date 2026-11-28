package com.myiot.site.bridge;

/** 리더 선출. MVP는 단일 인스턴스라 항상 리더(AlwaysLeader). 2차: K8s Lease 등으로 교체 (06 문서 §2.4). */
public interface LeaderElector {
    boolean isLeader();
}

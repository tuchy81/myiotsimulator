package com.myiot.site.testkit.edgestub;

/** 부하 형태: 엣지 N대 × 장치 M개 × 태그 T개 × 주기 (스펙 04 §9). */
public record LoadShape(int edges, int devices, int tags, long periodMs) {
    public LoadShape {
        if (edges < 1 || edges > 999) throw new IllegalArgumentException("edges must be 1..999");
        if (devices < 1 || devices > 99) throw new IllegalArgumentException("devices must be 1..99");
        if (tags < 1 || tags > 9999) throw new IllegalArgumentException("tags must be 1..9999");
        if (periodMs < 50) throw new IllegalArgumentException("periodMs must be >= 50");
    }
}

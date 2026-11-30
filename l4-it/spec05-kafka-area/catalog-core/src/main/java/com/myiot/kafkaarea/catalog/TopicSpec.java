package com.myiot.kafkaarea.catalog;

import java.util.Map;

/** 카탈로그가 기대하는 토픽 하나 (사이트 치환 뒤). configs 는 토픽 수준에서 맞춰야 하는 설정만 담는다. */
public record TopicSpec(String name, int partitions, short replicationFactor, Map<String, String> configs) {}

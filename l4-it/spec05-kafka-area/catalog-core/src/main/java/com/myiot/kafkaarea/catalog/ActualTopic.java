package com.myiot.kafkaarea.catalog;

import java.util.Map;

/** 클러스터에 실제로 있는 토픽. configs 는 토픽의 유효 설정값. */
public record ActualTopic(String name, int partitions, int replicationFactor, Map<String, String> configs) {}

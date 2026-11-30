package com.myiot.contracts.payload;

import java.util.Map;

/** iiot.device.health 값 (스펙 00 §6.3). metrics 키는 "_sys/"를 뺀 이름. */
public record Health(String edgeNodeId, long ts, Map<String, Object> metrics) {}

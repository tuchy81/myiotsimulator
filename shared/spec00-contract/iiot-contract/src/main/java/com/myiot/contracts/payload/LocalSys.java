package com.myiot.contracts.payload;

import java.util.Map;

/** local/v1/sys (스펙 00 §4). 60초 주기. metrics 키는 {@link com.myiot.contracts.SysMetrics}에서 "_sys/"를 뺀 이름. */
public record LocalSys(long ts, Map<String, Object> metrics) {}

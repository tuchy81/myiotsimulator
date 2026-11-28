package com.myiot.contracts.payload;

import java.util.Map;

/** iiot.cmd.audit 레코드. */
public record AuditEvent(String commandId, String event, String actor, long ts, Map<String, Object> detail) {}

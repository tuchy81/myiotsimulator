package com.myiot.contracts.payload;

import java.util.List;

/** local/v1/birth/{D} (스펙 00 §4). connector: opcua, modbus, lora, vendor. */
public record LocalBirth(String deviceId, String connector, List<TagDef> tags) {}

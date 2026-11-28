package com.myiot.contracts.payload;

import java.util.List;

/** local/v1/birth/{D}. */
public record LocalBirth(String deviceId, String protocol, long ts, List<TagDef> tags) {}

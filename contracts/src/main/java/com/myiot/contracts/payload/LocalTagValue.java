package com.myiot.contracts.payload;

/** local/v1/raw/{D} 배열의 원소. value는 Number, Boolean 또는 String. */
public record LocalTagValue(String tag, long ts, Object value, Quality quality) {}

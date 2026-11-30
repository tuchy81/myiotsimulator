package com.myiot.contracts.payload;

/** local/v1/birth/{D}의 태그 정의 (스펙 00 §4). */
public record TagDef(String tag, TagType type, String engUnit) {}

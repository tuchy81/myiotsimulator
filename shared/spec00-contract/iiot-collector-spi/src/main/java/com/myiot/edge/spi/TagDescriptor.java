package com.myiot.edge.spi;

/** type: 계약 TagType 이름 (Boolean, Int32, Int64, Float, Double, String). 엣지 설정의 태그 type과 같은 값이어야 한다. */
public record TagDescriptor(String tag, String type, String engUnit) {}

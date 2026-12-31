package com.myiot.edge.spi;

/** type: 계약 TagType 이름 (Boolean, Int16, Int32, Int64, UInt16, UInt32, UInt64, Float, Double, String). */
public record TagDescriptor(String tag, String type, String engUnit) {}

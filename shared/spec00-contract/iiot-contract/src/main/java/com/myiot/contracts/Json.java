package com.myiot.contracts;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.type.CollectionType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

/** 계약 페이로드 직렬화. 모든 모듈이 같은 설정을 쓰도록 한 곳에 둔다. */
public final class Json {
    public static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .setSerializationInclusion(JsonInclude.Include.ALWAYS);

    private Json() {}

    public static byte[] write(Object o) {
        try {
            return MAPPER.writeValueAsBytes(o);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static String writeString(Object o) {
        try {
            return MAPPER.writeValueAsString(o);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static <T> T read(byte[] b, Class<T> type) {
        try {
            return MAPPER.readValue(b, type);
        } catch (IOException e) {
            throw new IllegalArgumentException("invalid " + type.getSimpleName() + " JSON: " + e.getMessage(), e);
        }
    }

    public static <T> List<T> readList(byte[] b, Class<T> elem) {
        try {
            CollectionType t = MAPPER.getTypeFactory().constructCollectionType(List.class, elem);
            return MAPPER.readValue(b, t);
        } catch (IOException e) {
            throw new IllegalArgumentException("invalid " + elem.getSimpleName() + "[] JSON: " + e.getMessage(), e);
        }
    }
}

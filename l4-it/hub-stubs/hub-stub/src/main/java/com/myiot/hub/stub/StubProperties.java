package com.myiot.hub.stub;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param bootstrap  Kafka 주소
 * @param auth       mtls | plaintext
 * @param cert·key·ca PEM 파일 경로 (mtls일 때)
 * @param bindings   정적 바인딩 파일 (C13 대신)
 */
@ConfigurationProperties("stub")
public record StubProperties(String bootstrap, String auth, String cert, String key, String ca, String bindings) {}

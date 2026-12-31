package com.myiot.hub.stub;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param bootstrap  Kafka 주소
 * @param auth       mtls | plaintext
 * @param cert·key·ca PEM 파일 경로 (mtls일 때)
 * @param bindings   정적 바인딩 파일 (C13 대신)
 * @param hubServices true 면 l4-it/hub-services 가 C09·C14 를 맡는다: stub 의 C09(IngestStub)와 C14 자리(최신값 표)를 돌리지 않고
 *                   C16·C18 자리만 돈다 (v2.2, INTERFACES §6)
 * @param c13Url     hubServices 일 때 UNS 경로·AAS 참조를 C13(GET /api/bindings/export)에서 읽는다. 비우면 정적 파일
 */
@ConfigurationProperties("stub")
public record StubProperties(String bootstrap, String auth, String cert, String key, String ca, String bindings, boolean hubServices,
                             String c13Url) {}

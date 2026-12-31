package com.myiot.kafkaarea.catalog;

import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.payload.ConnectionPackage;
import java.util.ArrayList;
import java.util.List;

/** 접속 패키지 만들기 (스펙 00 §6.5, 스펙 05 §6.3-3). */
public final class ConnectionPackages {
    private ConnectionPackages() {}

    /**
     * 브리지 토픽 = 계약(스펙 00 §6.5)의 목록 + B03 리더 선출 토픽 iiot.bridge.leader.{site} (쓰기·읽기)
     * + 스탠바이의 BIRTH 캐시용 iiot.device.birth.{site} 읽기.
     * 계약 1.1의 ConnectionPackage.bridgeTopics 에는 리더 토픽이 없다 (계약에 올릴 후보). 브리지·사이트 콘솔의 패키지 검사는
     * "계약 목록이 모두 들어 있는가"만 보므로 더 들어 있어도 N-1 브리지가 받아들인다.
     */
    public static ConnectionPackage.TopicSet bridgeTopics(String site) {
        ConnectionPackage.TopicSet c = ConnectionPackage.bridgeTopics(site);
        List<String> w = new ArrayList<>(c.write());
        List<String> r = new ArrayList<>(c.read());
        w.add(KafkaTopics.bridgeLeader(site));
        r.add(KafkaTopics.bridgeLeader(site));
        r.add(KafkaTopics.birth(site));   // B03 스탠바이 준비: iiot.device.birth.{site} 로 BIRTH 캐시를 채운다
        return new ConnectionPackage.TopicSet(List.copyOf(w), List.copyOf(r));
    }

    public static ConnectionPackage forSite(String site, String bootstrapServers, String authMode, String caCertPem) {
        if (caCertPem == null || !caCertPem.contains("BEGIN CERTIFICATE")) {
            throw new IllegalArgumentException("CA 인증서(PEM)가 없습니다");
        }
        return new ConnectionPackage(site, bootstrapServers, SiteCode.bridgePrincipal(site),
                authMode == null ? "mtls" : authMode, bridgeTopics(site), caCertPem.trim() + "\n",
                ContractVersion.CURRENT);
    }
}

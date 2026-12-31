package com.myiot.edge.cmd;

import java.util.List;

/**
 * C04 {@code GET /internal/stats} 응답. edge-common InternalApi.CmdStats의 필드에 마지막 ACK(상태 파일 cmd.last, B14 (8))와
 * 명령 링크 상태(INTERFACES-v2.3 §4)를 더했다. C05는 JSON으로 읽어 없는 필드는 건너뛴다.
 */
public record CmdStatus(String version, boolean localEnabled, long received, long rejected, long verified,
                        CommandProcessor.Last last, List<Link> links) {
    /** 명령 링크 하나. loaded=false면 error에 이유 (version은 null). */
    public record Link(String name, String version, boolean loaded, String error, List<Device> devices) {}

    public record Device(String deviceId, boolean connected, String reason, long errCnt) {}
}

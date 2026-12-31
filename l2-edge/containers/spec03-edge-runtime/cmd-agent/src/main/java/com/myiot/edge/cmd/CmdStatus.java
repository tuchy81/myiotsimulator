package com.myiot.edge.cmd;

/**
 * C04 {@code GET /internal/stats} 응답. edge-common InternalApi.CmdStats의 필드에 마지막 ACK(상태 파일 cmd.last, B14 (8))와
 * 쓰기 대행 장치 수를 더했다. C05는 JSON으로 읽어 없는 필드는 건너뛴다.
 */
public record CmdStatus(String version, boolean localEnabled, long received, long rejected, long verified,
                        CommandProcessor.Last last, int proxyDevices) {}

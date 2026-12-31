package com.myiot.edge.common.driver;

import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.edgeconfig.EdgeConfig;

/**
 * 명령을 어느 경로로 쓰는가 (INTERFACES §1.5). C04와 수집 호스트가 같은 규칙을 써야 HB_EDGE를 두 곳에서 올리지 않는다.
 * <ul>
 *   <li>내장 경로: 장치의 connector가 내장 3종(opcua, modbus, lora)이면 C04가 PlcLink로 직접 쓴다 (HB_EDGE도 C04).</li>
 *   <li>쓰기 대행: 그 밖의 connector(jar 드라이버, vendor)이거나 {@code command.options.writeVia: driver}면
 *       C04가 local/v1/cmd/write로 지시하고 드라이버가 PLC에 쓴다 (HB_EDGE도 드라이버).</li>
 * </ul>
 * 공식 opcua·modbus 팩의 쓰기 구현을 시뮬레이터로 시험할 때(S3-25)는 {@code writeVia: driver}를 쓴다.
 */
public final class WriteRoute {
    public static final String OPTION = "writeVia";
    public static final String VIA_DRIVER = "driver";

    private WriteRoute() {}

    /** 명령 영역이 있고 쓰기 대행 경로로 가는 장치인가. */
    public static boolean viaDriver(EdgeConfig.Device d) {
        if (d == null || d.command() == null) return false;
        if (d.connector() == null || !BundleSpec.BUILTIN_DRIVERS.contains(d.connector())) return true;
        Object v = d.command().options() == null ? null : d.command().options().get(OPTION);
        return VIA_DRIVER.equals(v == null ? null : String.valueOf(v));
    }

    /** 명령 영역이 있고 C04 내장 경로(PlcLink)로 가는 장치인가. */
    public static boolean builtin(EdgeConfig.Device d) {
        return d != null && d.command() != null && !viaDriver(d);
    }
}

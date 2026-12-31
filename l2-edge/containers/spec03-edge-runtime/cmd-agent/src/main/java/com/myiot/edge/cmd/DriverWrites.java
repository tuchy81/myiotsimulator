package com.myiot.edge.cmd;

import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.payload.CmdWrite;
import com.myiot.contracts.payload.CmdWriteResult;

/** 쓰기 대행 경로 (B05 (6), INTERFACES §1.5). 실행부는 로컬 버스로, 시험은 가짜로 구현한다. */
public interface DriverWrites {
    /**
     * 그 장치의 드라이버가 쓰기를 대행하는가: TRUE(엣지 설정 allowWrite이고 팩이 write 선언, 장치가 대행 대상),
     * FALSE(허용 안 됨 → E_WHITELIST, cmd/write를 내지 않는다), null(드라이버에 닿지 않아 모름).
     */
    Boolean allowWrite(EdgeConfig.Device device);

    /** local/v1/cmd/write/{dev}를 내고 같은 writeId의 결과를 waitUntilTs까지 기다린다. 회신이 없으면 null. */
    CmdWriteResult write(CmdWrite w, long waitUntilTs) throws InterruptedException;
}

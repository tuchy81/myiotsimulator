package com.myiot.edge.driver.opcua;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.edge.spi.TagSample;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned;
import org.junit.jupiter.api.Test;

/** OPC UA 드라이버 팩: StatusCode 상위 2비트 → 품질 (스펙 00 §3.1), Milo 부호 없는 정수는 JDK 타입으로. */
class OpcUaDriverTest {
    @Test
    void statusCodeMapsToQualityAndValuesArePlainJdkTypes() {
        long now = 1_795_400_000_000L;
        TagSample good = OpcUaDriver.toSample("t", new DataValue(new Variant(245.0f), StatusCode.GOOD), now);
        assertEquals("GOOD", good.quality());
        assertEquals(245.0f, good.value());
        assertEquals(now, good.ts(), "ts는 엣지 수신 시각");
        assertEquals("UNCERTAIN", OpcUaDriver.toSample("t", new DataValue(new Variant(1.0f), new StatusCode(0x40000000L)), now).quality());
        TagSample bad = OpcUaDriver.toSample("t", new DataValue(new Variant(1.0f), new StatusCode(0x80000000L)), now);
        assertEquals("BAD", bad.quality());
        assertNull(bad.value());
        Object u = OpcUaDriver.toSample("t", new DataValue(new Variant(Unsigned.ushort(7))), now).value();
        assertEquals(7L, u, "UShort → Long (호스트에 Milo 클래스를 넘기지 않는다)");
    }
}

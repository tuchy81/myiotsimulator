package com.myiot.sim;

import com.myiot.sim.config.SimConfig;
import com.myiot.sim.engine.SignalEngine;
import java.net.ServerSocket;

final class TestSupport {
    static final String CUR = "\"DB10\".\"Weld\".\"Current\"";
    static final String VOLT = "\"DB10\".\"Weld\".\"Voltage\"";
    static final String SP = "\"DB10\".\"Weld\".\"CurrentSp\"";
    static final String STATE = "\"DB10\".\"Run\".\"State\"";
    static final String POWER = "\"DB10\".\"Weld\".\"Power\"";

    private TestSupport() {}

    static String yaml(long seed) {
        return """
                apiVersion: sim/v1
                seed: %d
                plcs:
                  - deviceId: PLC-03
                    template: weld-robot
                    opcua:  { port: 4842, namespaceIndex: 3 }
                    modbus: { port: 504 }
                    command: { base: '"DB20"."Cmd"', modbusBase: 2000 }
                  - deviceId: PUMP-01
                    template: pump
                  - deviceId: GEN-01
                    template: generic
                    tagCount: 50
                """.formatted(seed);
    }

    static SignalEngine engine(long seed) { return new SignalEngine(SimConfig.parse(yaml(seed)), null); }

    static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }
}

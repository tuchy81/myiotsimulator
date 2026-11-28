package com.myiot.sim.plc;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** plc-sim.yml. */
public record SimConfig(int port, List<Unit> units) {

    public record Unit(int unitId, List<Reg> registers) {}

    public record Reg(String address, String type, String byteOrder, Signal signal) {}

    /** kind: sine | ramp | random | step | counter | const. */
    public record Signal(String kind, Double offset, Double amp, Double periodSec, Double min, Double max,
                         List<Double> values, Double start, Double stepPerSec, Double value) {
        double d(Double v, double def) { return v == null ? def : v; }
    }

    public static SimConfig load(Path p) throws IOException {
        return new ObjectMapper(new YAMLFactory()).configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .readValue(p.toFile(), SimConfig.class);
    }
}

package com.myiot.sim.plc;

import java.util.concurrent.ThreadLocalRandom;

/** 파형 계산. t = 시뮬레이터 기동 후 경과 초. */
public final class Signals {
    private Signals() {}

    public static double eval(SimConfig.Signal s, double t) {
        if (s == null) return 0;
        double period = s.d(s.periodSec(), 60);
        return switch (s.kind()) {
            case "sine" -> s.d(s.offset(), 0) + s.d(s.amp(), 1) * Math.sin(2 * Math.PI * t / period);
            case "ramp" -> {
                double min = s.d(s.min(), 0), max = s.d(s.max(), 100);
                yield min + (max - min) * ((t % period) / period);
            }
            case "random" -> ThreadLocalRandom.current().nextDouble(s.d(s.min(), 0), s.d(s.max(), 1));
            case "step" -> s.values() == null || s.values().isEmpty() ? 0 : s.values().get((int) (t / period) % s.values().size());
            case "counter" -> s.d(s.start(), 0) + Math.floor(t * s.d(s.stepPerSec(), 1));
            case "const" -> s.d(s.value(), 0);
            default -> throw new IllegalArgumentException("unknown signal kind " + s.kind());
        };
    }
}

package com.myiot.sim.engine;

import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.TagType;
import com.myiot.sim.expr.Expr;
import com.myiot.sim.modbus.WordCodec;
import java.util.Random;

/** 가상 PLC의 태그 1개. 모든 접근은 소유한 {@link VirtualPlc}의 잠금 안에서 한다. */
public final class Tag {
    public static final int TREND_POINTS = 60;

    public final String name;
    public final TagType type;
    public final String unit;
    /** holding register 주소(0 기준). 없으면 Modbus에 노출하지 않는다. */
    public final Integer modbus;
    /** 이 명령 번호로 값을 바꿀 수 있다 (스펙 01 §4.1). */
    public final Integer writableByCommand;

    private final long rngSeed;
    Model model;
    Random rng;
    long modelStartTick;

    double value;
    String text;
    long sourceTsMs;

    /** 값 직접 지정 (모델 일시 정지). */
    boolean manual;
    double manualValue;
    String manualText;

    // 장애 주입 상태 (스펙 01 §5)
    Quality forcedQuality;
    boolean frozen;
    boolean burst;

    // 60초 추세 (1초 간격)
    final double[] trendV = new double[TREND_POINTS];
    final long[] trendT = new long[TREND_POINTS];
    int trendN;
    int trendPos;

    Tag(String name, TagType type, String unit, Integer modbus, Integer writableByCommand, Model model, long rngSeed) {
        this.name = name;
        this.type = type;
        this.unit = unit;
        this.modbus = modbus;
        this.writableByCommand = writableByCommand;
        this.rngSeed = rngSeed;
        setModel(model, 0);
    }

    void setModel(Model m, long tick) {
        this.model = m;
        this.modelStartTick = tick;
        this.rng = new Random(rngSeed);
        this.manual = false;
    }

    public int words() { return WordCodec.words(type); }

    void update(long tick, long nowMs, Expr.Env env) {
        if (frozen) return;
        double v;
        String s = null;
        if (manual) {
            v = manualValue;
            s = manualText;
        } else {
            v = model.next((tick - modelStartTick) * Model.DT, rng, env);
            s = model.text();
        }
        if (burst) v = perturb(v, tick);
        value = coerce(type, v);
        text = s;
        sourceTsMs = nowMs;
    }

    /** burst 장애: 100ms마다 값이 반드시 바뀌게 한다. */
    private double perturb(double v, long tick) {
        boolean odd = (tick & 1) == 1;
        return switch (type) {
            case BOOL -> odd ? 1 : 0;
            case INT32, INT64 -> v + (odd ? 1 : 0);
            case STRING -> v;
            default -> v + (odd ? 1 : -1) * Math.max(Math.abs(v) * 1e-3, 0.01);
        };
    }

    void pushTrend(long nowMs) {
        trendV[trendPos] = value;
        trendT[trendPos] = nowMs;
        trendPos = (trendPos + 1) % TREND_POINTS;
        if (trendN < TREND_POINTS) trendN++;
    }

    public static double coerce(TagType type, double v) {
        if (Double.isNaN(v)) return type == TagType.FLOAT || type == TagType.DOUBLE ? v : 0;
        return switch (type) {
            case BOOL -> v >= 0.5 ? 1 : 0;
            case INT32 -> Math.rint(Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, v)));
            case INT64 -> Math.rint(v);
            case FLOAT -> (double) (float) v;
            default -> v;
        };
    }

    /** 타입에 맞는 자바 값 (Boolean, Integer, Long, Float, Double, String). */
    Object typedValue() {
        return switch (type) {
            case BOOL -> value != 0;
            case INT32 -> (int) value;
            case INT64 -> (long) value;
            case FLOAT -> (float) value;
            case DOUBLE -> value;
            case STRING -> text == null ? "" : text;
        };
    }
}

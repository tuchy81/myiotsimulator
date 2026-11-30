package com.myiot.sim.engine;

import com.myiot.sim.expr.Expr;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * 신호 모델 8종 (스펙 01 §4.2). 값은 "모델 시작 후 경과 초 t"와 태그별 난수열로만 정해진다.
 * 벽시계를 쓰지 않으므로 같은 seed면 같은 값 열이 나온다 (S1-04).
 */
public abstract class Model {
    /** 엔진 갱신 간격(초). 100ms (스펙 01 §2). */
    public static final double DT = 0.1;

    private final Map<String, Object> spec;

    protected Model(Map<String, Object> spec) { this.spec = spec; }

    /** 설정 원문 (kind + 매개변수). API가 그대로 돌려준다. */
    public Map<String, Object> spec() { return spec; }

    public abstract double next(double t, Random rng, Expr.Env env);

    /** String 태그의 값. constant 모델만 가진다. */
    public String text() { return null; }

    public boolean isFormula() { return false; }

    public static Model constant(double v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", "constant");
        m.put("value", v);
        return new Constant(m);
    }

    public static Model of(Map<String, Object> spec, Path csvDir) {
        if (spec == null) throw new IllegalArgumentException("model 없음");
        Map<String, Object> s = new LinkedHashMap<>(spec);
        String kind = String.valueOf(s.get("kind"));
        return switch (kind) {
            case "constant" -> new Constant(s);
            case "sine" -> new Sine(s);
            case "ramp" -> new Ramp(s);
            case "randomWalk" -> new RandomWalk(s);
            case "step" -> new Step(s);
            case "counter" -> new Counter(s);
            case "csvReplay" -> new CsvReplay(s, csvDir);
            case "formula" -> new Formula(s);
            default -> throw new IllegalArgumentException("모르는 모델 kind: " + kind);
        };
    }

    static double num(Map<String, Object> s, String key, Double def) {
        Object v = s.get(key);
        if (v == null) {
            if (def == null) throw new IllegalArgumentException(s.get("kind") + " 모델에 " + key + " 가 필요하다");
            return def;
        }
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof Boolean b) return b ? 1 : 0;
        try {
            return Double.parseDouble(v.toString().trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " 는 숫자여야 한다: " + v);
        }
    }

    static double[] nums(Map<String, Object> s, String key) {
        Object v = s.get(key);
        if (v instanceof List<?> l) {
            double[] out = new double[l.size()];
            for (int i = 0; i < out.length; i++) {
                Object o = l.get(i);
                out[i] = o instanceof Number n ? n.doubleValue() : o instanceof Boolean b ? (b ? 1 : 0) : Double.parseDouble(o.toString());
            }
            return out;
        }
        if (v == null) throw new IllegalArgumentException(s.get("kind") + " 모델에 " + key + " 가 필요하다");
        return new double[] {num(s, key, null)};
    }

    static final class Constant extends Model {
        final double v;
        final String text;

        Constant(Map<String, Object> s) {
            super(s);
            Object raw = s.get("value");
            if (raw == null) throw new IllegalArgumentException("constant 모델에 value 가 필요하다");
            double d = 0;
            String t = null;
            if (raw instanceof Number n) d = n.doubleValue();
            else if (raw instanceof Boolean b) d = b ? 1 : 0;
            else {
                t = raw.toString();
                try { d = Double.parseDouble(t.trim()); } catch (NumberFormatException e) { d = 0; }
            }
            v = d;
            text = t != null ? t : raw.toString();
        }

        @Override public double next(double t, Random rng, Expr.Env env) { return v; }

        @Override public String text() { return text; }
    }

    static final class Sine extends Model {
        final double mid, amp, period, noise;

        Sine(Map<String, Object> s) {
            super(s);
            double min = num(s, "min", null), max = num(s, "max", null);
            mid = (min + max) / 2;
            amp = (max - min) / 2;
            period = Math.max(0.1, num(s, "periodSec", 60.0));
            noise = num(s, "noise", 0.0);
        }

        @Override public double next(double t, Random rng, Expr.Env env) {
            double v = mid + amp * Math.sin(2 * Math.PI * t / period);
            return noise > 0 ? v + noise * rng.nextGaussian() : v;
        }
    }

    static final class Ramp extends Model {
        final double from, to, dur;
        final boolean repeat;

        Ramp(Map<String, Object> s) {
            super(s);
            from = num(s, "from", null);
            to = num(s, "to", null);
            dur = Math.max(0.1, num(s, "durationSec", 60.0));
            repeat = num(s, "repeat", 1.0) != 0;
        }

        @Override public double next(double t, Random rng, Expr.Env env) {
            double f = repeat ? (t % dur) / dur : Math.min(t / dur, 1);
            return from + (to - from) * f;
        }
    }

    /** step은 1초당 최대 변화량이다. 100ms마다 그 비율만큼 움직인다. */
    static final class RandomWalk extends Model {
        final double step, min, max;
        double cur;

        RandomWalk(Map<String, Object> s) {
            super(s);
            cur = num(s, "start", 0.0);
            step = num(s, "step", 1.0);
            min = num(s, "min", -Double.MAX_VALUE);
            max = num(s, "max", Double.MAX_VALUE);
        }

        @Override public double next(double t, Random rng, Expr.Env env) {
            cur += (rng.nextDouble() * 2 - 1) * step * Math.sqrt(DT);
            cur = Math.max(min, Math.min(max, cur));
            return cur;
        }
    }

    static final class Step extends Model {
        final double[] values, dwell;
        final double total;

        Step(Map<String, Object> s) {
            super(s);
            values = nums(s, "values");
            double[] d = s.get("dwellSec") == null ? new double[] {10} : nums(s, "dwellSec");
            if (values.length == 0) throw new IllegalArgumentException("step 모델의 values 가 비었다");
            dwell = new double[values.length];
            double sum = 0;
            for (int i = 0; i < values.length; i++) {
                dwell[i] = Math.max(0.1, d[Math.min(i, d.length - 1)]);
                sum += dwell[i];
            }
            total = sum;
        }

        @Override public double next(double t, Random rng, Expr.Env env) {
            double x = t % total;
            for (int i = 0; i < values.length; i++) {
                if (x < dwell[i]) return values[i];
                x -= dwell[i];
            }
            return values[values.length - 1];
        }
    }

    static final class Counter extends Model {
        final double start, inc, rollover;

        Counter(Map<String, Object> s) {
            super(s);
            start = num(s, "start", 0.0);
            inc = num(s, "incPerSec", 1.0);
            rollover = num(s, "rollover", 0.0);
        }

        @Override public double next(double t, Random rng, Expr.Env env) {
            double v = start + inc * t;
            return rollover > 0 ? v % rollover : v;
        }
    }

    /**
     * CSV의 한 열을 순서대로 재생한다. 한 줄이 intervalSec(기본 1초)이고 speed 배로 빨리 감는다. 끝나면 처음부터.
     * column은 머리글 이름 또는 0부터 세는 열 번호다.
     */
    static final class CsvReplay extends Model {
        final double[] data;
        final double speed, interval;

        CsvReplay(Map<String, Object> s, Path csvDir) {
            super(s);
            Object file = s.get("file");
            if (file == null) throw new IllegalArgumentException("csvReplay 모델에 file 이 필요하다");
            Path p = Path.of(file.toString());
            if (!p.isAbsolute() && csvDir != null) p = csvDir.resolve(p).normalize();
            data = load(p, s.get("column") == null ? "0" : s.get("column").toString());
            speed = Math.max(1e-6, num(s, "speed", 1.0));
            interval = Math.max(1e-3, num(s, "intervalSec", 1.0));
        }

        static double[] load(Path p, String column) {
            List<String> lines;
            try {
                lines = new ArrayList<>(Files.readAllLines(p));
            } catch (java.io.IOException e) {
                throw new IllegalArgumentException("CSV를 읽을 수 없다: " + p);
            }
            lines.removeIf(l -> l.isBlank() || l.startsWith("#"));
            if (lines.isEmpty()) throw new IllegalArgumentException("CSV가 비었다: " + p);
            String[] head = lines.get(0).split(",");
            int col = -1;
            boolean hasHeader = false;
            for (int i = 0; i < head.length; i++) if (head[i].trim().equals(column)) { col = i; hasHeader = true; }
            if (col < 0) {
                try { col = Integer.parseInt(column.trim()); } catch (NumberFormatException e) { throw new IllegalArgumentException("CSV 열이 없다: " + column); }
                try { Double.parseDouble(head[Math.min(col, head.length - 1)].trim()); } catch (NumberFormatException e) { hasHeader = true; }
            }
            List<Double> out = new ArrayList<>();
            for (int i = hasHeader ? 1 : 0; i < lines.size(); i++) {
                String[] c = lines.get(i).split(",");
                if (col >= c.length) continue;
                try { out.add(Double.parseDouble(c[col].trim())); } catch (NumberFormatException ignore) { /* 깨진 줄은 건너뛴다 */ }
            }
            if (out.isEmpty()) throw new IllegalArgumentException("CSV에 숫자가 없다: " + p + " 열 " + column);
            return out.stream().mapToDouble(Double::doubleValue).toArray();
        }

        @Override public double next(double t, Random rng, Expr.Env env) {
            long idx = (long) Math.floor(t * speed / interval + 1e-9);
            return data[(int) (idx % data.length)];
        }
    }

    static final class Formula extends Model {
        final Expr expr;

        Formula(Map<String, Object> s) {
            super(s);
            Object e = s.get("expr");
            if (e == null) throw new IllegalArgumentException("formula 모델에 expr 이 필요하다");
            expr = Expr.parse(e.toString());
        }

        @Override public double next(double t, Random rng, Expr.Env env) { return expr.eval(env); }

        @Override public boolean isFormula() { return true; }
    }
}

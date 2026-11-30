package com.myiot.sim.expr;

import java.util.ArrayList;
import java.util.List;

/**
 * 작은 수식 평가기. formula 모델과 인터록 조건에 쓴다 (스펙 01 §4.2, §4.3).
 * 예: {@code tag("\"DB10\".\"Run\".\"State\"") != 1}, {@code cmd.value < 80 || cmd.value > 320}.
 * 참·거짓은 1·0이다. 문자열은 tag() 인자로만 쓰며 큰따옴표(역슬래시 이스케이프) 또는 작은따옴표로 적는다.
 */
public final class Expr {
    public interface Env {
        /** 변수 (cmd.value, cmd.code, cmd.seq, t). 모르면 NaN. */
        double var(String name);

        /** 다른 태그의 현재값. 없으면 NaN. */
        double tag(String name);
    }

    private interface Node {
        double eval(Env env);
    }

    private final String src;
    private final Node root;

    private Expr(String src, Node root) {
        this.src = src;
        this.root = root;
    }

    public static Expr parse(String src) {
        if (src == null || src.isBlank()) throw new IllegalArgumentException("빈 수식");
        P p = new P(src);
        Node n = p.or();
        p.ws();
        if (p.i < src.length()) throw p.err("해석할 수 없는 부분");
        return new Expr(src, n);
    }

    public double eval(Env env) { return root.eval(env); }

    public boolean test(Env env) { return truthy(root.eval(env)); }

    public String source() { return src; }

    private static boolean truthy(double v) { return v != 0 && !Double.isNaN(v); }

    private static double b(boolean v) { return v ? 1 : 0; }

    private static final class P {
        final String s;
        int i;

        P(String s) { this.s = s; }

        IllegalArgumentException err(String msg) {
            return new IllegalArgumentException("수식 오류(" + msg + ") 위치 " + i + ": " + s);
        }

        void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }

        boolean eat(String tok) {
            ws();
            if (s.startsWith(tok, i)) { i += tok.length(); return true; }
            return false;
        }

        Node or() {
            Node l = and();
            while (eat("||")) { Node a = l, c = and(); l = e -> b(truthy(a.eval(e)) || truthy(c.eval(e))); }
            return l;
        }

        Node and() {
            Node l = cmp();
            while (eat("&&")) { Node a = l, c = cmp(); l = e -> b(truthy(a.eval(e)) && truthy(c.eval(e))); }
            return l;
        }

        Node cmp() {
            Node a = add();
            if (eat("==")) { Node c = add(); return e -> b(a.eval(e) == c.eval(e)); }
            if (eat("!=")) { Node c = add(); return e -> b(a.eval(e) != c.eval(e)); }
            if (eat("<=")) { Node c = add(); return e -> b(a.eval(e) <= c.eval(e)); }
            if (eat(">=")) { Node c = add(); return e -> b(a.eval(e) >= c.eval(e)); }
            if (eat("<")) { Node c = add(); return e -> b(a.eval(e) < c.eval(e)); }
            if (eat(">")) { Node c = add(); return e -> b(a.eval(e) > c.eval(e)); }
            return a;
        }

        Node add() {
            Node l = mul();
            while (true) {
                if (eat("+")) { Node a = l, c = mul(); l = e -> a.eval(e) + c.eval(e); }
                else if (eat("-")) { Node a = l, c = mul(); l = e -> a.eval(e) - c.eval(e); }
                else return l;
            }
        }

        Node mul() {
            Node l = unary();
            while (true) {
                if (eat("*")) { Node a = l, c = unary(); l = e -> a.eval(e) * c.eval(e); }
                else if (eat("/")) { Node a = l, c = unary(); l = e -> a.eval(e) / c.eval(e); }
                else if (eat("%")) { Node a = l, c = unary(); l = e -> a.eval(e) % c.eval(e); }
                else return l;
            }
        }

        Node unary() {
            ws();
            if (i < s.length() && s.charAt(i) == '!' && !s.startsWith("!=", i)) { i++; Node a = unary(); return e -> b(!truthy(a.eval(e))); }
            if (eat("-")) { Node a = unary(); return e -> -a.eval(e); }
            return primary();
        }

        Node primary() {
            ws();
            if (i >= s.length()) throw err("끝이 잘림");
            char c = s.charAt(i);
            if (c == '(') {
                i++;
                Node n = or();
                if (!eat(")")) throw err(") 없음");
                return n;
            }
            if (Character.isDigit(c) || c == '.') {
                int st = i;
                while (i < s.length() && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.')) i++;
                if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                    i++;
                    if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                    while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
                }
                double v;
                try { v = Double.parseDouble(s.substring(st, i)); } catch (NumberFormatException ex) { throw err("숫자"); }
                return e -> v;
            }
            if (Character.isLetter(c) || c == '_') {
                int st = i;
                while (i < s.length() && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_' || s.charAt(i) == '.')) i++;
                String id = s.substring(st, i);
                ws();
                if (i < s.length() && s.charAt(i) == '(') {
                    i++;
                    return call(id);
                }
                if (id.equals("true")) return e -> 1;
                if (id.equals("false")) return e -> 0;
                return e -> e.var(id);
            }
            throw err("예상하지 못한 문자 '" + c + "'");
        }

        Node call(String fn) {
            if (fn.equals("tag")) {
                String name = string();
                if (!eat(")")) throw err(") 없음");
                return e -> e.tag(name);
            }
            List<Node> args = new ArrayList<>();
            if (!eat(")")) {
                do { args.add(or()); } while (eat(","));
                if (!eat(")")) throw err(") 없음");
            }
            Node[] a = args.toArray(new Node[0]);
            int n = a.length;
            switch (fn) {
                case "abs": need(fn, n, 1); return e -> Math.abs(a[0].eval(e));
                case "sqrt": need(fn, n, 1); return e -> Math.sqrt(a[0].eval(e));
                case "sin": need(fn, n, 1); return e -> Math.sin(a[0].eval(e));
                case "cos": need(fn, n, 1); return e -> Math.cos(a[0].eval(e));
                case "floor": need(fn, n, 1); return e -> Math.floor(a[0].eval(e));
                case "ceil": need(fn, n, 1); return e -> Math.ceil(a[0].eval(e));
                case "round": need(fn, n, 1); return e -> Math.rint(a[0].eval(e));
                case "min": need(fn, n, 2); return e -> Math.min(a[0].eval(e), a[1].eval(e));
                case "max": need(fn, n, 2); return e -> Math.max(a[0].eval(e), a[1].eval(e));
                case "pow": need(fn, n, 2); return e -> Math.pow(a[0].eval(e), a[1].eval(e));
                case "if": need(fn, n, 3); return e -> truthy(a[0].eval(e)) ? a[1].eval(e) : a[2].eval(e);
                default: throw err("모르는 함수 " + fn);
            }
        }

        void need(String fn, int got, int want) {
            if (got != want) throw err(fn + " 인자 수는 " + want);
        }

        String string() {
            ws();
            if (i >= s.length() || (s.charAt(i) != '"' && s.charAt(i) != '\'')) throw err("문자열이 와야 한다");
            char q = s.charAt(i++);
            StringBuilder sb = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '\\' && i < s.length()) sb.append(s.charAt(i++));
                else if (c == q) return sb.toString();
                else sb.append(c);
            }
            throw err("문자열이 닫히지 않음");
        }
    }
}

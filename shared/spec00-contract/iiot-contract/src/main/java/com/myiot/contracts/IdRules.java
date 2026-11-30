package com.myiot.contracts;

import java.util.regex.Pattern;

/** 식별자 규칙 (04-contracts §1). '/', '+', '#'는 어떤 ID에도 들어갈 수 없다. */
public final class IdRules {
    public static final Pattern NODE_ID = Pattern.compile("^[A-Z0-9-]{1,32}$");
    public static final Pattern METRIC_NAME = Pattern.compile("^[a-z0-9_]+(/[a-z0-9_]+)*$");
    public static final Pattern ASSET_ID = Pattern.compile("^AST-[0-9]{6}$");
    public static final Pattern METRIC_ID = Pattern.compile("^[A-Z0-9_]{1,64}$");
    public static final int METRIC_NAME_MAX = 128;

    private IdRules() {}

    /** site / group_id, edge_node_id, device_id 공통 규칙. */
    public static boolean isNodeId(String s) {
        return s != null && NODE_ID.matcher(s).matches();
    }

    public static boolean isMetricName(String s) {
        return s != null && s.length() <= METRIC_NAME_MAX && METRIC_NAME.matcher(s).matches();
    }

    public static boolean isAssetId(String s) {
        return s != null && ASSET_ID.matcher(s).matches();
    }

    public static boolean isMetricId(String s) {
        return s != null && METRIC_ID.matcher(s).matches();
    }

    public static String requireNodeId(String s, String what) {
        if (!isNodeId(s)) throw new IllegalArgumentException(what + " violates " + NODE_ID.pattern() + ": " + s);
        return s;
    }
}

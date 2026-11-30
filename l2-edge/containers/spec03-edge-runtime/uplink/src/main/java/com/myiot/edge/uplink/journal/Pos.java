package com.myiot.edge.uplink.journal;

/** 저널 위치: 세그먼트 이름(seg-YYYYMMDDHH)과 그 안의 id. 세그먼트 이름은 사전순이 시간순이다. */
public record Pos(String segment, long id) implements Comparable<Pos> {
    /** 모든 기록보다 앞. 커서가 아직 없을 때 쓴다. */
    public static final Pos START = new Pos("", 0);

    @Override
    public int compareTo(Pos o) {
        int c = segment.compareTo(o.segment);
        return c != 0 ? c : Long.compare(id, o.id);
    }

    public boolean before(Pos o) {
        return compareTo(o) < 0;
    }

    @Override
    public String toString() {
        return segment.isEmpty() ? "START" : segment + "#" + id;
    }
}

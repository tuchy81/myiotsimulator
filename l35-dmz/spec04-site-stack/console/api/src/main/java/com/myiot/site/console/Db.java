package com.myiot.site.console;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** JdbcTemplate 얇은 포장: 행을 camelCase 키의 Map으로 돌려준다(그대로 JSON 응답에 쓴다). */
@Component
public class Db {
    private final JdbcTemplate jdbc;

    public Db(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> rows(String sql, Object... args) {
        return jdbc.query(sql, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            var md = rs.getMetaData();
            for (int c = 1; c <= md.getColumnCount(); c++) m.put(camel(md.getColumnLabel(c)), rs.getObject(c));
            return m;
        }, args);
    }

    public Map<String, Object> row(String sql, Object... args) {
        List<Map<String, Object>> l = rows(sql, args);
        return l.isEmpty() ? null : l.get(0);
    }

    public int update(String sql, Object... args) {
        return jdbc.update(sql, args);
    }

    public long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }

    public String setting(String k, String def) {
        List<String> l = jdbc.queryForList("select v from setting where k = ?", String.class, k);
        return l.isEmpty() || l.get(0) == null ? def : l.get(0);
    }

    public void setSetting(String k, String v) {
        jdbc.update("insert into setting(k, v) values (?, ?) on conflict (k) do update set v = excluded.v", k, v);
    }

    static String camel(String s) {
        StringBuilder b = new StringBuilder();
        boolean up = false;
        for (char ch : s.toCharArray()) {
            if (ch == '_') up = true;
            else {
                b.append(up ? Character.toUpperCase(ch) : ch);
                up = false;
            }
        }
        return b.toString();
    }
}

package com.myiot.site.extadapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Json;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.TagType;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class MapperTest {
    private static JsonNode json(String s) throws Exception {
        return Json.MAPPER.readTree(s);
    }

    private static ExtSource.TagMapping m(String path, String tag, TagType type) {
        return new ExtSource.TagMapping(path, tag, type, null);
    }

    @Test
    void jsonPathWalksObjectsAndArrays() throws Exception {
        JsonNode root = json("{\"a\":{\"b\":1,\"list\":[{\"x\":10},{\"x\":20}]},\"temp\":21.5,\"n\":null,\"k y\":7}");
        assertThat(JsonPath.parse("$.temp").eval(root).doubleValue()).isEqualTo(21.5);
        assertThat(JsonPath.parse("$.a.b").eval(root).intValue()).isEqualTo(1);
        assertThat(JsonPath.parse("$.a.list[1].x").eval(root).intValue()).isEqualTo(20);
        assertThat(JsonPath.parse("$['k y']").eval(root).intValue()).isEqualTo(7);
        assertThat(JsonPath.parse("$").eval(root)).isSameAs(root);
        assertThat(JsonPath.parse("$.n").eval(root).isNull()).isTrue();
        assertThat(JsonPath.parse("$.missing").eval(root)).isNull();
        assertThat(JsonPath.parse("$.a.list[5].x").eval(root)).isNull();
        assertThat(JsonPath.parse("$.temp.deeper").eval(root)).isNull();
        assertThat(JsonPath.parse("$[0]").eval(json("[4,5]")).intValue()).isEqualTo(4);
    }

    @Test
    void badJsonPathsAreRejected() {
        for (String p : new String[] {"temp", "", "$..a", "$.a[", "$.a[x]", "$.a[-1]", "$a"}) {
            assertThatThrownBy(() -> JsonPath.parse(p)).as(p).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> JsonPath.parse(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void mapsTypesSkipsMissingAndMarksWrongTypeBad() throws Exception {
        Mapper mapper = new Mapper(List.of(
                m("$.temp", "env/temp", TagType.FLOAT),
                m("$.hum", "env/hum", TagType.DOUBLE),
                m("$.cnt", "cnt", TagType.INT32),
                m("$.big", "big", TagType.INT64),
                m("$.door.open", "door/open", TagType.BOOL),
                m("$.status", "status", TagType.STRING),
                m("$.absent", "absent", TagType.FLOAT),
                m("$.temp_text", "temp_text", TagType.FLOAT),
                m("$.status", "status_as_int", TagType.INT32),
                m("$.temp", "temp_as_bool", TagType.BOOL),
                m("$.nul", "nul", TagType.FLOAT),
                m("$.whole", "whole", TagType.INT32),
                m("$.temp", "frac_as_int", TagType.INT32),
                m("$.big", "big_as_int32", TagType.INT32),
                m("$.cnt", "cnt_as_string", TagType.STRING),
                m("$.door", "obj_as_string", TagType.STRING)));
        Sample s = mapper.map(json("{\"temp\":21.5,\"hum\":40,\"cnt\":7,\"big\":5000000000,\"door\":{\"open\":true},"
                + "\"status\":\"RUN\",\"temp_text\":\"21.5\",\"nul\":null,\"whole\":3.0}"), 1234);
        assertThat(s.ts()).isEqualTo(1234);
        Map<String, Sample.Value> v = s.values().stream().collect(Collectors.toMap(Sample.Value::tag, x -> x));

        assertThat(v.get("env/temp").value()).isEqualTo(21.5f);
        assertThat(v.get("env/hum").value()).isEqualTo(40.0);
        assertThat(v.get("cnt").value()).isEqualTo(7);
        assertThat(v.get("big").value()).isEqualTo(5_000_000_000L);
        assertThat(v.get("door/open").value()).isEqualTo(true);
        assertThat(v.get("status").value()).isEqualTo("RUN");
        assertThat(v.get("whole").value()).isEqualTo(3);
        assertThat(v.get("cnt_as_string").value()).isEqualTo("7");
        for (String good : List.of("env/temp", "env/hum", "cnt", "big", "door/open", "status", "whole")) {
            assertThat(v.get(good).quality()).as(good).isEqualTo(Quality.GOOD);
        }
        // 경로가 없으면 메트릭을 건너뛴다
        assertThat(v).doesNotContainKey("absent");
        // 타입이 맞지 않으면 값 없이 BAD
        for (String bad : List.of("temp_text", "status_as_int", "temp_as_bool", "nul", "frac_as_int", "big_as_int32", "obj_as_string")) {
            assertThat(v.get(bad).value()).as(bad).isNull();
            assertThat(v.get(bad).quality()).as(bad).isEqualTo(Quality.BAD);
        }
    }

    @Test
    void coerceAfterSpoolRoundTrip() {
        assertThat(Mapper.coerce(21.5, TagType.FLOAT)).isEqualTo(21.5f);
        assertThat(Mapper.coerce(7, TagType.INT64)).isEqualTo(7L);
        assertThat(Mapper.coerce(7L, TagType.INT32)).isEqualTo(7);
        assertThat(Mapper.coerce(7.5, TagType.INT32)).isNull();
        assertThat(Mapper.coerce("RUN", TagType.FLOAT)).isNull();
        assertThat(Mapper.coerce(true, TagType.BOOL)).isEqualTo(true);
        assertThat(Mapper.coerce(null, TagType.STRING)).isNull();
    }

    @Test
    void sourceValidation() {
        List<ExtSource.TagMapping> ok = List.of(new ExtSource.TagMapping("$.temp", "env/temp", TagType.FLOAT, "C"));
        assertThat(new ExtSource("lora01", "ext-lora01", "EXT-LORA01-01", "DEV-01", true, ok).problem()).isNull();
        assertThat(new ExtSource("lora01", "ext-lora01", "EXT-LORA01-01", null, null, ok).problem()).isNull();
        assertThat(new ExtSource("lora01", "ext-lora01", "EXT-LORA01-01", null, null, ok).isEnabled()).isTrue();
        assertThat(new ExtSource("lora01", "ext-lora01", "EXT-LORA01-01", null, null, ok).device()).isEqualTo("DEV-01");
        // 가상 엣지 ID는 EXT-로 시작하고 노드 ID 규칙을 지켜야 한다
        assertThat(new ExtSource("x", "ext-x", "WELD-EDGE-012", null, true, ok).problem()).contains("virtualEdge");
        assertThat(new ExtSource("x", "ext-x", "EXT-lora-01", null, true, ok).problem()).contains("virtualEdge");
        assertThat(new ExtSource("x", "a/b", "EXT-X-01", null, true, ok).problem()).contains("username");
        assertThat(new ExtSource("x", "ext-x", "EXT-X-01", null, true,
                List.of(new ExtSource.TagMapping("$.t", "Env/Temp", TagType.FLOAT, null))).problem()).contains("tag");
        assertThat(new ExtSource("x", "ext-x", "EXT-X-01", null, true,
                List.of(new ExtSource.TagMapping("t", "env/temp", TagType.FLOAT, null))).problem()).contains("JSON path");
        assertThat(new ExtSource("x", "ext-x", "EXT-X-01", null, true, List.of(ok.get(0), ok.get(0))).problem()).contains("duplicate");
    }

    @Test
    void sourceListJsonFromConsole() {
        String body = "[{\"name\":\"lora01\",\"username\":\"ext-lora01\",\"virtualEdge\":\"EXT-LORA01-01\",\"deviceId\":\"DEV-01\","
                + "\"enabled\":true,\"mapping\":[{\"path\":\"$.temp\",\"tag\":\"env/temp\",\"type\":\"Float\",\"engUnit\":\"C\"}],\"extra\":1}]";
        List<ExtSource> list = Json.readList(body.getBytes(), ExtSource.class);
        assertThat(list).hasSize(1);
        ExtSource s = list.get(0);
        assertThat(s.problem()).isNull();
        assertThat(s.mappings().get(0).type()).isEqualTo(TagType.FLOAT);
        assertThat(s.mappings().get(0).engUnit()).isEqualTo("C");
    }

    @Test
    void usernameFromTopic() {
        assertThat(ExtTopics.username("ext/v1/ext-lora01/up/data")).isEqualTo("ext-lora01");
        assertThat(ExtTopics.username("ext/v1/ext-lora01")).isEqualTo("ext-lora01");
        assertThat(ExtTopics.username("ext/v1//x")).isNull();
        assertThat(ExtTopics.username("spBv1.0/STATE/bridge-HHI-D01-P03")).isNull();
    }
}

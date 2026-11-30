package com.myiot.site.extadapter;

import static org.assertj.core.api.Assertions.assertThat;

import com.myiot.contracts.payload.Quality;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SpoolTest {
    private static final long DAY = 86_400_000L;
    private static final String EDGE = "EXT-LORA01-01";

    @TempDir
    Path dir;

    private static Sample sample(long ts, double v) {
        return new Sample(ts, List.of(new Sample.Value("env/temp", v, Quality.GOOD), new Sample.Value("status", null, Quality.BAD)));
    }

    @Test
    void replaysInWriteOrderAndEmptiesFile() throws Exception {
        Spool spool = new Spool(dir, EDGE, 1 << 20, DAY);
        assertThat(spool.isEmpty()).isTrue();
        for (int i = 1; i <= 5; i++) spool.append(sample(1000 + i, i), 2000);
        assertThat(spool.isEmpty()).isFalse();
        assertThat(Files.exists(dir.resolve(EDGE + ".spool"))).isTrue();

        List<Sample> first = spool.poll(2, 2000);
        assertThat(first).extracting(Sample::ts).containsExactly(1001L, 1002L);
        assertThat(first.get(0).values().get(0).value()).isEqualTo(1.0);
        assertThat(first.get(0).values().get(1).value()).isNull();
        assertThat(first.get(0).values().get(1).quality()).isEqualTo(Quality.BAD);
        // 읽는 도중에 들어온 것은 뒤에 붙는다
        spool.append(sample(1006, 6), 2000);
        assertThat(spool.poll(10, 2000)).extracting(Sample::ts).containsExactly(1003L, 1004L, 1005L, 1006L);
        assertThat(spool.isEmpty()).isTrue();
        assertThat(spool.pendingBytes()).isZero();
        assertThat(Files.exists(dir.resolve(EDGE + ".spool"))).isFalse();
        assertThat(spool.poll(10, 2000)).isEmpty();
    }

    @Test
    void readPositionSurvivesRestart() throws Exception {
        Spool spool = new Spool(dir, EDGE, 1 << 20, DAY);
        for (int i = 1; i <= 4; i++) spool.append(sample(i, i), 10);
        assertThat(spool.poll(1, 10)).extracting(Sample::ts).containsExactly(1L);

        Spool reopened = new Spool(dir, EDGE, 1 << 20, DAY);
        assertThat(reopened.isEmpty()).isFalse();
        assertThat(reopened.poll(10, 10)).extracting(Sample::ts).containsExactly(2L, 3L, 4L);
        assertThat(new Spool(dir, EDGE, 1 << 20, DAY).isEmpty()).isTrue();
    }

    @Test
    void entriesOlderThanMaxAgeAreDropped() throws Exception {
        Spool spool = new Spool(dir, EDGE, 1 << 20, DAY);
        long now = 10 * DAY;
        spool.append(sample(now - DAY - 1000, 1), now);
        spool.append(sample(now - DAY - 1, 2), now);
        spool.append(sample(now - DAY + 1000, 3), now);
        spool.append(sample(now - 5, 4), now);
        assertThat(spool.poll(10, now)).extracting(Sample::ts).containsExactly(now - DAY + 1000, now - 5);
        assertThat(spool.expired()).isEqualTo(2);
        assertThat(spool.isEmpty()).isTrue();
    }

    @Test
    void sizeCapDropsOldestFirst() throws Exception {
        Spool probe = new Spool(dir, "EXT-PROBE-01", 1 << 20, DAY);
        probe.append(sample(1000, 1), 2000);
        long line = probe.pendingBytes();

        Spool spool = new Spool(dir, EDGE, line * 10, DAY);
        for (int i = 0; i < 25; i++) {
            spool.append(sample(1000 + i, 1), 2000);
            assertThat(spool.pendingBytes()).isLessThanOrEqualTo(line * 10);
        }
        assertThat(spool.dropped()).isGreaterThan(0);
        List<Sample> rest = spool.poll(100, 2000);
        // 가장 새것은 남고, 남은 것은 연속이며 순서대로다
        assertThat(rest.get(rest.size() - 1).ts()).isEqualTo(1024);
        assertThat(rest.size() + spool.dropped()).isEqualTo(25);
        for (int i = 1; i < rest.size(); i++) assertThat(rest.get(i).ts()).isEqualTo(rest.get(i - 1).ts() + 1);
    }

    @Test
    void brokenLinesAreSkipped() throws Exception {
        Spool spool = new Spool(dir, EDGE, 1 << 20, DAY);
        spool.append(sample(1, 1), 10);
        Files.writeString(dir.resolve(EDGE + ".spool"), "not json\n", StandardOpenOption.APPEND);
        spool = new Spool(dir, EDGE, 1 << 20, DAY);
        spool.append(sample(2, 2), 10);
        Files.writeString(dir.resolve(EDGE + ".spool"), "{\"ts\":3,\"v\":[", StandardOpenOption.APPEND); // 쓰다 만 줄
        spool = new Spool(dir, EDGE, 1 << 20, DAY);
        assertThat(spool.poll(10, 10)).extracting(Sample::ts).containsExactly(1L, 2L);
        assertThat(spool.isEmpty()).isTrue();
    }

    @Test
    void fallsBackToTempDirWhenNotWritable() throws Exception {
        Path file = Files.createFile(dir.resolve("plain-file"));
        Path chosen = AdapterService.writableDir(file.resolve("sub").toString());
        assertThat(chosen).isNotEqualTo(file.resolve("sub"));
        assertThat(Files.isWritable(chosen)).isTrue();
        assertThat(AdapterService.writableDir(dir.resolve("ok").toString())).isEqualTo(dir.resolve("ok"));
    }
}

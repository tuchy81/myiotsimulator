package com.myiot.site.extadapter;

import com.myiot.contracts.Json;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * 가상 엣지 1개의 디스크 버퍼 (스펙 04 §7 "디스크 버퍼(24시간)"). 엣지 C03의 저널을 단순화한 것이다.
 * <ul>
 *   <li>파일 {@code {dir}/{virtualEdge}.spool}: 매핑된 샘플을 JSON 한 줄씩 덧붙인다 (FIFO).</li>
 *   <li>읽은 위치는 {@code .spool.off}에 적는다. 다 읽으면 두 파일을 비운다.
 *       읽은 뒤 발행 전에 죽으면 그 묶음은 잃는다 (QoS 0 발행이라 확인 응답도 없다).</li>
 *   <li>maxAge(24시간)보다 오래된 줄은 읽을 때 버린다.</li>
 *   <li>maxBytes를 넘으면 가장 오래된 것부터 버려 80% 아래로 줄인다 (파일을 다시 쓴다).</li>
 *   <li>C03 저널과 달리 세그먼트·fsync·체크섬이 없다. 한 프로세스가 한 파일만 쓴다고 본다.</li>
 * </ul>
 * 동기화는 호출하는 쪽(VirtualEdge)이 한다.
 */
public final class Spool {
    private final Path file;
    private final Path offsetFile;
    private final long maxBytes;
    private final long maxAgeMs;
    private long size;
    private long offset;
    private long expired;
    private long dropped;

    public Spool(Path dir, String virtualEdge, long maxBytes, long maxAgeMs) throws IOException {
        this.file = dir.resolve(virtualEdge + ".spool");
        this.offsetFile = dir.resolve(virtualEdge + ".spool.off");
        this.maxBytes = maxBytes;
        this.maxAgeMs = maxAgeMs;
        this.size = Files.exists(file) ? Files.size(file) : 0;
        long off = 0;
        if (Files.exists(offsetFile)) {
            try {
                off = Long.parseLong(Files.readString(offsetFile).trim());
            } catch (NumberFormatException e) {
                off = 0;
            }
        }
        this.offset = Math.max(0, Math.min(off, size));
        if (offset >= size) reset();
    }

    public boolean isEmpty() { return offset >= size; }
    public long pendingBytes() { return size - offset; }
    public long expired() { return expired; }
    public long dropped() { return dropped; }

    public void append(Sample s, long now) throws IOException {
        byte[] line = (Json.writeString(s) + "\n").getBytes(StandardCharsets.UTF_8);
        if (pendingBytes() + line.length > maxBytes) shrink((long) (maxBytes * 0.8) - line.length, now);
        Files.write(file, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        size += line.length;
    }

    /** 오래된 것부터 최대 max건을 꺼낸다. 기한이 지난 줄은 세지 않고 버린다. */
    public List<Sample> poll(int max, long now) throws IOException {
        List<Sample> out = new ArrayList<>();
        if (isEmpty() || max <= 0) return out;
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            in.skipNBytes(offset);
            ByteArrayOutputStream line = new ByteArrayOutputStream(256);
            while (out.size() < max) {
                int len = readLine(in, line);
                if (len < 0) {
                    offset = size; // 끝. 줄바꿈 없이 남은 조각(쓰다 죽은 흔적)은 버린다
                    break;
                }
                offset += len;
                Sample s = parse(line.toByteArray());
                if (s == null) continue;
                if (s.ts() < now - maxAgeMs) {
                    expired++;
                    continue;
                }
                out.add(s);
            }
        }
        if (isEmpty()) reset();
        else Files.writeString(offsetFile, Long.toString(offset));
        return out;
    }

    /** 남은 분량이 target 바이트 이하가 되도록 오래된 줄(과 기한이 지난 줄)을 버리고 파일을 다시 쓴다. */
    private void shrink(long target, long now) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        long kept = 0;
        if (Files.exists(file)) {
            long remaining = pendingBytes();
            try (InputStream in = new BufferedInputStream(Files.newInputStream(file));
                 var out = Files.newOutputStream(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                in.skipNBytes(offset);
                ByteArrayOutputStream line = new ByteArrayOutputStream(256);
                int len;
                while ((len = readLine(in, line)) >= 0) {
                    byte[] raw = line.toByteArray();
                    Sample s = parse(raw);
                    boolean old = s != null && s.ts() < now - maxAgeMs;
                    if (s == null || old || remaining > Math.max(0, target)) {
                        remaining -= len;
                        if (old) expired++;
                        else if (s != null) dropped++;
                        continue;
                    }
                    out.write(raw);
                    out.write('\n');
                    kept += len;
                }
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
        size = kept;
        offset = 0;
        Files.deleteIfExists(offsetFile);
    }

    private void reset() throws IOException {
        Files.deleteIfExists(file);
        Files.deleteIfExists(offsetFile);
        size = 0;
        offset = 0;
    }

    /** 한 줄을 buf에 담고 읽은 바이트 수(줄바꿈 포함)를 돌려준다. 끝이면 -1. 줄바꿈 없이 끝난 조각은 버린다. */
    private static int readLine(InputStream in, ByteArrayOutputStream buf) throws IOException {
        buf.reset();
        int n = 0;
        int b;
        while ((b = in.read()) >= 0) {
            n++;
            if (b == '\n') return n;
            buf.write(b);
        }
        return -1;
    }

    private static Sample parse(byte[] line) {
        try {
            Sample s = Json.read(line, Sample.class);
            return s.values() == null ? null : s;
        } catch (IllegalArgumentException e) {
            return null; // 깨진 줄은 건너뛴다
        }
    }
}

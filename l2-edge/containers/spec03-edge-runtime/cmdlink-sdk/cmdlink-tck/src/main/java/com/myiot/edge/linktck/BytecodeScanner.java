package com.myiot.edge.linktck;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * 금지 API 바이트코드 검사 (B05 (2) 금지 항목, B16-4 명령 링크 검수. driver-tck BytecodeScanner와 같은 규칙의 사본 — 두 TCK는 서로 의존하지 않는다). 클래스 파일의 상수 풀에서 메서드·클래스 참조를 읽어 찾는다.
 * 금지: 프로세스 실행(Runtime.exec, ProcessBuilder), 네이티브 로드(System/Runtime.load·loadLibrary), 서버 소켓
 * (ServerSocket, ServerSocketChannel, AsynchronousServerSocketChannel, SSLServerSocket), 종료(System.exit, Runtime.exit·halt),
 * 리플렉션 접근 제어 해제(setAccessible, trySetAccessible), Unsafe.
 * 문자열로 클래스 이름을 만들어 리플렉션으로 부르는 우회는 찾지 못한다 — 컨테이너 설정(읽기 전용 루트, 비-root, 포트 미게시)이 2차 방어다.
 */
public final class BytecodeScanner {
    public record Finding(String clazz, String ref, String rule) {
        @Override
        public String toString() {
            return clazz + " → " + ref + " (" + rule + ")";
        }
    }

    private static final Set<String> FORBIDDEN_CLASSES = Set.of(
            "java/lang/ProcessBuilder", "java/net/ServerSocket", "javax/net/ssl/SSLServerSocket", "javax/net/ServerSocketFactory",
            "java/nio/channels/ServerSocketChannel", "java/nio/channels/AsynchronousServerSocketChannel",
            "sun/misc/Unsafe", "jdk/internal/misc/Unsafe");
    private static final Set<String> REFLECT_OWNERS = Set.of("java/lang/reflect/AccessibleObject", "java/lang/reflect/Field",
            "java/lang/reflect/Method", "java/lang/reflect/Constructor", "java/lang/reflect/Executable");

    private BytecodeScanner() {}

    static String rule(String owner, String name) {
        if (FORBIDDEN_CLASSES.contains(owner)) return owner.endsWith("Unsafe") ? "unsafe" : owner.contains("Process") ? "process" : "server-socket";
        if (owner.equals("java/lang/Runtime") && name.equals("exec")) return "process";
        if ((owner.equals("java/lang/System") || owner.equals("java/lang/Runtime")) && (name.equals("load") || name.equals("loadLibrary"))) return "native";
        if (owner.equals("java/lang/System") && name.equals("exit")) return "exit";
        if (owner.equals("java/lang/Runtime") && (name.equals("exit") || name.equals("halt"))) return "exit";
        if (REFLECT_OWNERS.contains(owner) && (name.equals("setAccessible") || name.equals("trySetAccessible"))) return "set-accessible";
        return null;
    }

    /** 클래스 파일 하나. */
    public static List<Finding> scanClass(byte[] bytes) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        if (in.readInt() != 0xCAFEBABE) throw new IOException("not a class file");
        in.readUnsignedShort();
        in.readUnsignedShort();
        int n = in.readUnsignedShort();
        String[] utf8 = new String[n];
        int[] classIdx = new int[n];
        int[][] ref = new int[n][]; // Methodref·InterfaceMethodref·Fieldref: {class, nameAndType}
        int[][] nat = new int[n][];
        for (int i = 1; i < n; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1 -> utf8[i] = in.readUTF();
                case 3, 4 -> in.readInt();
                case 5, 6 -> {
                    in.readLong();
                    i++;
                }
                case 7 -> classIdx[i] = in.readUnsignedShort();
                case 8, 16, 19, 20 -> in.readUnsignedShort();
                case 9, 10, 11 -> ref[i] = new int[] {in.readUnsignedShort(), in.readUnsignedShort()};
                case 12 -> nat[i] = new int[] {in.readUnsignedShort(), in.readUnsignedShort()};
                case 15 -> {
                    in.readUnsignedByte();
                    in.readUnsignedShort();
                }
                case 17, 18 -> {
                    in.readUnsignedShort();
                    in.readUnsignedShort();
                }
                default -> throw new IOException("unknown constant pool tag " + tag);
            }
        }
        in.readUnsignedShort();
        int thisIdx = in.readUnsignedShort();
        String self = classIdx[thisIdx] > 0 ? utf8[classIdx[thisIdx]] : "?";
        Set<Finding> out = new LinkedHashSet<>();
        for (int i = 1; i < n; i++) {
            if (classIdx[i] > 0) {
                String c = utf8[classIdx[i]];
                if (c != null) {
                    String bare = c.replaceFirst("^\\[+L", "").replaceFirst(";$", "");
                    if (FORBIDDEN_CLASSES.contains(bare)) out.add(new Finding(self, bare, rule(bare, "")));
                }
            }
            if (ref[i] != null) {
                int ci = ref[i][0];
                int ni = ref[i][1];
                String owner = classIdx[ci] > 0 ? utf8[classIdx[ci]] : null;
                String name = nat[ni] != null ? utf8[nat[ni][0]] : null;
                if (owner == null || name == null) continue;
                String r = rule(owner, name);
                if (r != null) out.add(new Finding(self, owner + "." + name, r));
            }
        }
        return new ArrayList<>(out);
    }

    /** jar 하나의 모든 클래스. */
    public static List<Finding> scanJar(Path jar) throws IOException {
        List<Finding> out = new ArrayList<>();
        try (JarFile jf = new JarFile(jar.toFile())) {
            for (JarEntry e : java.util.Collections.list(jf.entries())) {
                if (!e.getName().endsWith(".class") || e.getName().startsWith("META-INF/versions/") && e.getName().contains("module-info")) continue;
                if (e.getName().endsWith("module-info.class")) continue;
                try (InputStream s = jf.getInputStream(e)) {
                    out.addAll(scanClass(s.readAllBytes()));
                } catch (IOException x) {
                    out.add(new Finding(e.getName(), "unreadable class: " + x.getMessage(), "parse"));
                }
            }
        }
        return out;
    }
}

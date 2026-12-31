package com.myiot.edge.tck;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** 금지 API 바이트코드 검사 (B05 (2), driver-tck T9). */
class BytecodeScannerTest {
    /** 실행하지 않는다. 상수 풀에 금지 참조를 남기려고만 둔다. */
    @SuppressWarnings("unused")
    static final class Bad {
        void exec() throws Exception { Runtime.getRuntime().exec(new String[] {"sh"}); }

        void pb() { new ProcessBuilder("sh"); }

        void nat() { System.loadLibrary("x"); }

        void nat2() { System.load("/x.so"); }

        void server() throws Exception { new java.net.ServerSocket(0).close(); }

        void exit() { System.exit(3); }

        void reflect(java.lang.reflect.Field f) { f.setAccessible(true); }
    }

    @SuppressWarnings("unused")
    static final class Clean {
        int sum(int a, int b) { return a + b; }

        void client() throws Exception { new java.net.Socket().close(); }
    }

    static byte[] bytes(Class<?> c) throws Exception {
        try (InputStream s = c.getResourceAsStream(c.getSimpleName().isEmpty() ? null : "/" + c.getName().replace('.', '/') + ".class")) {
            return s.readAllBytes();
        }
    }

    @Test
    void findsEveryForbiddenCategory() throws Exception {
        List<BytecodeScanner.Finding> f = BytecodeScanner.scanClass(bytes(Bad.class));
        Set<String> rules = f.stream().map(BytecodeScanner.Finding::rule).collect(Collectors.toSet());
        assertEquals(Set.of("process", "native", "server-socket", "exit", "set-accessible"), rules, f.toString());
        Set<String> refs = f.stream().map(BytecodeScanner.Finding::ref).collect(Collectors.toSet());
        assertTrue(refs.contains("java/lang/Runtime.exec"));
        assertTrue(refs.contains("java/lang/System.loadLibrary"));
        assertTrue(refs.contains("java/lang/System.load"));
        assertTrue(refs.contains("java/lang/System.exit"));
        assertTrue(refs.contains("java/lang/reflect/Field.setAccessible"));
        assertTrue(refs.contains("java/net/ServerSocket"));
    }

    @Test
    void cleanClassHasNoFinding() throws Exception {
        assertEquals(List.of(), BytecodeScanner.scanClass(bytes(Clean.class)));
    }

    @Test
    void typeNamesFollowTheContract() {
        assertTrue(DriverTck.validType("Float"));
        assertTrue(DriverTck.validType("UInt16"));
        assertTrue(DriverTck.validType("Boolean"));
        assertFalse(DriverTck.validType("Complex"));
        assertFalse(DriverTck.validType(null));
    }
}

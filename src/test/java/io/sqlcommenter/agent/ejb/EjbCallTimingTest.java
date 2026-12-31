package io.sqlcommenter.agent.ejb;

import io.sqlcommenter.agent.core.AgentConfig;
import io.sqlcommenter.agent.transformer.EjbCallRuntime;
import io.sqlcommenter.agent.transformer.EjbClientTransformer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.*;

class EjbCallTimingTest {

    private static final String REMOTE = "remote+http://host:8080";

    @TempDir Path dir;
    private EjbCallLogger logger;

    /** Charge les doublures org.jboss.ejb.client.* après passage dans le transformer. */
    private static final class InstrumentingLoader extends ClassLoader {
        InstrumentingLoader() { super(EjbCallTimingTest.class.getClassLoader()); }

        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith("org.jboss.ejb.client.")) return super.loadClass(name, resolve);
            Class<?> loaded = findLoadedClass(name);
            if (loaded != null) return loaded;
            String path = name.replace('.', '/');
            try (InputStream in = getParent().getResourceAsStream(path + ".class")) {
                byte[] original = in.readAllBytes();
                byte[] changed = new EjbClientTransformer().transform(this, path, null, null, original);
                byte[] b = changed != null ? changed : original;
                return defineClass(name, b, 0, b.length);
            } catch (IOException e) { throw new ClassNotFoundException(name, e); }
        }
    }

    private void start(String extra) {
        logger = new EjbCallLogger(AgentConfig.parse("ejb.log.file=" + dir.resolve("ejb.log") + extra));
        EjbCallRuntime.setRecorder(logger);
    }

    @AfterEach void stop() { EjbCallRuntime.setRecorder(null); if (logger != null) logger.close(); }

    private List<String> lines() throws IOException {
        logger.close();
        Path f = dir.resolve("ejb.log");
        return Files.exists(f) ? Files.readAllLines(f) : java.util.Collections.<String>emptyList();
    }

    private static Object call(ClassLoader cl, String destination, Method m, Callable<Object> body) throws Exception {
        Class<?> h = cl.loadClass("org.jboss.ejb.client.EJBInvocationHandler");
        Object handler = h.getConstructor(String.class, Callable.class).newInstance(destination, body);
        try {
            return h.getMethod("call", Method.class).invoke(handler, m);
        } catch (InvocationTargetException e) { throw (Exception) e.getCause(); }
    }

    private static Method method() throws Exception { return String.class.getMethod("concat", String.class); }

    @Test void logs_name_method_and_duration() throws Exception {
        start("");
        assertEquals("r", call(new InstrumentingLoader(), REMOTE, method(), () -> { Thread.sleep(50); return "r"; }));
        List<String> l = lines();
        assertEquals(1, l.size());
        String s = l.get(0);
        assertTrue(s.contains("ejb=\"app/module/OrderBean\""), s);
        assertTrue(s.contains("method=\"concat(String)\""), s);
        assertTrue(s.contains("status=OK mode=sync"), s);
        assertTrue(s.contains("destination=\"" + REMOTE + "\""), s);
        double ms = Double.parseDouble(s.replaceAll(".*duration_ms=([0-9.]+).*", "$1"));
        assertTrue(ms >= 49 && ms < 2000, s);
    }

    @Test void logs_error_and_rethrows_what_the_caller_would_see() throws Exception {
        start("");
        RuntimeException e = assertThrows(RuntimeException.class, () -> call(new InstrumentingLoader(), REMOTE,
                method(), () -> { throw new IllegalStateException("x"); }));
        assertEquals("traduite", e.getMessage());
        String s = lines().get(0);
        assertTrue(s.contains("status=ERROR") && s.contains("error=\"java.lang.RuntimeException\""), s);
    }

    @Test void ignores_proxy_methods_without_request() throws Exception {
        start("");
        assertEquals("toString", call(new InstrumentingLoader(), REMOTE, null, () -> "r"));
        assertTrue(lines().isEmpty());
    }

    @Test void same_jvm_calls_are_excluded_unless_requested() throws Exception {
        start("");
        call(new InstrumentingLoader(), "local:-", method(), () -> "r");
        assertTrue(lines().isEmpty());
        start(",ejb.log.include_local=true");
        call(new InstrumentingLoader(), "local:-", method(), () -> "r");
        assertEquals(1, lines().size());
    }

    @Test void nested_calls_are_logged_separately() throws Exception {
        start("");
        ClassLoader cl = new InstrumentingLoader();
        call(cl, "remote://outer:1", method(), () -> call(cl, "remote://inner:1", method(), () -> "r"));
        List<String> l = lines();
        assertEquals(2, l.size());
        assertTrue(l.get(0).contains("inner") && l.get(1).contains("outer"), l.toString());
    }

    @Test void min_duration_filters_fast_calls() throws Exception {
        start(",ejb.log.min_duration_ms=1000");
        call(new InstrumentingLoader(), REMOTE, method(), () -> "r");
        assertTrue(lines().isEmpty());
    }

    @Test void rotates_and_keeps_max_files() throws Exception {
        RollingFileWriter w = new RollingFileWriter(dir.resolve("r.log").toFile(), 20, 3);
        for (int i = 0; i < 10; i++) w.write("ligne-" + i + "-0123456");
        w.close();
        assertTrue(Files.readAllLines(dir.resolve("r.log")).get(0).startsWith("ligne-9"));
        assertTrue(Files.readAllLines(dir.resolve("r.log.1")).get(0).startsWith("ligne-8"));
        assertTrue(Files.readAllLines(dir.resolve("r.log.2")).get(0).startsWith("ligne-7"));
        assertFalse(Files.exists(dir.resolve("r.log.3")));
    }
}

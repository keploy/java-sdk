package io.keploy.dedup;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Logback async safety: XML config + AsyncAppender holds; the scan call-site latch
 * holds whatever class or method schedules the reload; and the negative cache of
 * resolved non-Logback supertypes (KNOWN_NON_LOGBACK_TYPES)
 * must never turn a Logback extension into a miss: a verdict reached through one
 * class loader is not a verdict for another loader that defines the same name, and
 * a walk that could not read every supertype must cache nothing.
 */
public class LogbackAsyncSafetyTest {

    private static final String ASYNC_BASE = "ch/qos/logback/core/AsyncAppenderBase";

    @After
    public void reset() {
        ServerEntries.setHookStatusForTests(false, false, false);
        KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
    }

    // An XML config can wire AsyncAppender to an encoder that renders raw argument
    // objects on the worker (logstash-logback-encoder StructuredArguments, Logback's
    // JsonEncoder): app getters/toString() run on an untracked thread with no app
    // class extending a Logback type. XML + AsyncAppender must hold, in either load
    // order and on the runtime worker-start path; programmatic AsyncAppender with
    // stock classes stays clean.
    @Test
    public void xmlConfiguredAsyncAppenderHoldsInEitherOrder() {
        ServerEntries entries = new ServerEntries(true, Collections.<String>emptySet(), null);
        ClassLoader loader = LogbackAsyncSafetyTest.class.getClassLoader();
        Thread worker = new Thread(() -> { });
        String[] caller = new String[1];
        String[] xmlConfigs = {
                "ch/qos/logback/classic/joran/action/ConfigurationAction",
                "ch/qos/logback/classic/model/processor/ConfigurationModelHandler",
                "ch/qos/logback/classic/model/processor/ConfigurationModelHandlerFull",
        };
        for (String xml : xmlConfigs) {
            ServerEntries.setHookStatusForTests(false, false, false);
            entries.transform(loader, xml, null, null, scanConfigClass(xml, "anyScanMethod"));
            assertFalse(xml + " alone (XML, no AsyncAppender) stays clean",
                    ServerEntries.hasUnhookedAsyncDispatcher());
            entries.transform(loader, ASYNC_BASE, null, null, simpleClass(ASYNC_BASE, "java/lang/Object"));
            assertTrue(xml + " then AsyncAppenderBase MUST hold", ServerEntries.hasUnhookedAsyncDispatcher());

            ServerEntries.setHookStatusForTests(false, false, false);
            entries.transform(loader, ASYNC_BASE, null, null, simpleClass(ASYNC_BASE, "java/lang/Object"));
            assertFalse("programmatic AsyncAppender with stock classes stays clean",
                    ServerEntries.hasUnhookedAsyncDispatcher());
            entries.transform(loader, xml, null, null, scanConfigClass(xml, "anyScanMethod"));
            assertTrue("AsyncAppenderBase then " + xml + " MUST hold", ServerEntries.hasUnhookedAsyncDispatcher());

            ServerEntries.setHookStatusForTests(false, false, false);
            entries.transform(loader, xml, null, null, scanConfigClass(xml, "anyScanMethod"));
            assertFalse("AsyncAppender worker start after " + xml + " MUST NOT be allowlisted",
                    SinkAllowlist.isAllowlistedThreadStart(worker, "ch.qos.logback.core.AsyncAppenderBase", caller));
            assertTrue(ServerEntries.hasUnhookedAsyncDispatcher());
        }
    }

    // Logback 1.3.0-1.3.8 and 1.4.0-1.4.8 schedule ReconfigureOnChangeTask from
    // ConfigurationModelHandler, 1.5.28+ from scheduleReconfigureOnChangeTask: the
    // call-site latch must not depend on the class or method the schedule sits in.
    @Test
    public void scanScheduleLatchesAtCallSiteWhateverItsMethodName() throws Exception {
        ServerEntries entries = new ServerEntries(true, Collections.<String>emptySet(), null);
        ClassLoader loader = LogbackAsyncSafetyTest.class.getClassLoader();
        String[][] rows = {
                {"ch/qos/logback/classic/model/processor/ConfigurationModelHandler", "processScanAttrib"},
                {"ch/qos/logback/classic/model/processor/ConfigurationModelHandlerFull",
                        "scheduleReconfigureOnChangeTask"},
        };
        for (String[] row : rows) {
            ServerEntries.setHookStatusForTests(false, false, false);
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            byte[] out = entries.transform(loader, row[0], null, null, scanConfigClass(row[0], row[1]));
            assertNotNull(row[0] + " must be instrumented at its call site", out);
            assertFalse(ServerEntries.hasUnhookedAsyncDispatcher());
            assertFalse(ServerEntries.hadAsyncHookFailure());
            Class<?> cls = define(loader, row[0].replace('/', '.'), out);
            Object inst = cls.getDeclaredConstructor().newInstance();
            Method m = cls.getDeclaredMethod(row[1], boolean.class, ScheduledExecutorService.class);
            final AtomicInteger calls = new AtomicInteger();
            ScheduledExecutorService exec = (ScheduledExecutorService) Proxy.newProxyInstance(loader,
                    new Class<?>[]{ScheduledExecutorService.class}, (p, method, args) -> {
                        if ("scheduleAtFixedRate".equals(method.getName())) {
                            calls.incrementAndGet();
                        }
                        return null;
                    });
            m.invoke(inst, Boolean.FALSE, exec);
            assertFalse(row[0] + "." + row[1] + " without scan keeps asyncExecutors",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            m.invoke(inst, Boolean.TRUE, exec);
            assertEquals(1, calls.get());
            assertTrue(row[0] + "." + row[1] + " with scan MUST latch",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
        }
    }

    // Two webapps (or a DevTools restart loader) define org/thirdparty/SharedBase:
    // in loader A it is a plain class, in loader B it extends a Logback appender.
    // The JVM transforms an app subclass BEFORE it loads that subclass's superclass,
    // so the app subclass in loader B is classified by the resource walk alone.
    @Test
    public void negativeVerdictFromOneLoaderDoesNotHideLogbackBaseInAnother() {
        Set<String> app = new HashSet<>(Arrays.asList("com/acme/WebA", "com/acme/WebB"));
        ServerEntries entries = new ServerEntries(true, app, null);
        ServerEntries.setHookStatusForTests(false, false, false);
        ClassLoader parent = LogbackAsyncSafetyTest.class.getClassLoader();
        ClassLoader loaderA = resourceLoader(parent, "org/thirdparty/SharedBase",
                simpleClass("org/thirdparty/SharedBase", "java/lang/Object"));
        ClassLoader loaderB = resourceLoader(parent, "org/thirdparty/SharedBase",
                simpleClass("org/thirdparty/SharedBase", "ch/qos/logback/core/AppenderBase"));

        entries.transform(loaderA, ASYNC_BASE, null, null, simpleClass(ASYNC_BASE, "java/lang/Object"));
        entries.transform(loaderA, "com/acme/WebA", null, null,
                simpleClass("com/acme/WebA", "org/thirdparty/SharedBase"));
        assertFalse("loader A's plain SharedBase subclass is not a Logback extension",
                ServerEntries.hasUnhookedAsyncDispatcher());

        entries.transform(loaderB, "com/acme/WebB", null, null,
                simpleClass("com/acme/WebB", "org/thirdparty/SharedBase"));
        assertTrue("loader B's SharedBase extends AppenderBase: its app subclass MUST latch with"
                        + " AsyncAppenderBase, whatever loader A's SharedBase was",
                ServerEntries.hasUnhookedAsyncDispatcher());
    }

    // org/thirdparty/Mid is readable but its superclass org/thirdparty/Gen is not (a
    // class generated at runtime has no .class resource). The first walk cannot decide,
    // so it must not cache Mid as non-Logback; once Gen itself is transformed and seen
    // to extend a Logback type, a later app subclass of Mid must latch.
    @Test
    public void walkThatCouldNotReadEverySupertypeCachesNothing() {
        Set<String> app = new HashSet<>(Arrays.asList("com/acme/First", "com/acme/Second"));
        ServerEntries entries = new ServerEntries(true, app, null);
        ServerEntries.setHookStatusForTests(false, false, false);
        ClassLoader loader = resourceLoader(LogbackAsyncSafetyTest.class.getClassLoader(),
                "org/thirdparty/Mid", simpleClass("org/thirdparty/Mid", "org/thirdparty/Gen"));

        entries.transform(loader, ASYNC_BASE, null, null, simpleClass(ASYNC_BASE, "java/lang/Object"));
        entries.transform(loader, "com/acme/First", null, null,
                simpleClass("com/acme/First", "org/thirdparty/Mid"));
        assertFalse("Gen is unreadable, so First cannot be classified yet",
                ServerEntries.hasUnhookedAsyncDispatcher());

        entries.transform(loader, "org/thirdparty/Gen", null, null,
                simpleClass("org/thirdparty/Gen", "ch/qos/logback/core/UnsynchronizedAppenderBase"));
        entries.transform(loader, "com/acme/Second", null, null,
                simpleClass("com/acme/Second", "org/thirdparty/Mid"));
        assertTrue("Mid -> Gen -> UnsynchronizedAppenderBase: Second MUST latch; an incomplete walk"
                        + " must not have cached Mid as non-Logback",
                ServerEntries.hasUnhookedAsyncDispatcher());
    }

    private static Class<?> define(ClassLoader parent, final String binaryName, final byte[] bytes)
            throws ClassNotFoundException {
        return new ClassLoader(parent) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (binaryName.equals(name)) {
                    return defineClass(name, bytes, 0, bytes.length);
                }
                return super.loadClass(name, resolve);
            }
        }.loadClass(binaryName);
    }

    // void <method>(boolean scan, ScheduledExecutorService exec) {
    //   if (scan) exec.scheduleAtFixedRate(null, 60000L, 60000L, TimeUnit.MILLISECONDS);
    // }
    private static byte[] scanConfigClass(String internalName, String method) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, method,
                "(ZLjava/util/concurrent/ScheduledExecutorService;)V", null, null);
        mv.visitCode();
        Label skip = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitJumpInsn(Opcodes.IFEQ, skip);
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitLdcInsn(60000L);
        mv.visitLdcInsn(60000L);
        mv.visitFieldInsn(Opcodes.GETSTATIC, "java/util/concurrent/TimeUnit", "MILLISECONDS",
                "Ljava/util/concurrent/TimeUnit;");
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/concurrent/ScheduledExecutorService",
                "scheduleAtFixedRate",
                "(Ljava/lang/Runnable;JJLjava/util/concurrent/TimeUnit;)Ljava/util/concurrent/ScheduledFuture;",
                true);
        mv.visitInsn(Opcodes.POP);
        mv.visitLabel(skip);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static ClassLoader resourceLoader(ClassLoader parent, final String internalName, final byte[] bytes) {
        final String resource = internalName + ".class";
        return new ClassLoader(parent) {
            @Override
            public InputStream getResourceAsStream(String name) {
                if (resource.equals(name)) {
                    return new ByteArrayInputStream(bytes);
                }
                return super.getResourceAsStream(name);
            }
        };
    }

    private static byte[] simpleClass(String internalName, String superName) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, superName, null);
        MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(1, 1);
        ctor.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}

package io.keploy.dedup;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.keploy.dedup.bootstrap.KeploySinkBridge;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.springframework.core.task.TaskDecorator;
import org.springframework.core.task.support.TaskExecutorAdapter;

/**
 * Unit tests for {@link KeploySinkBridge} re-entrancy / agent-internal guards
 * and {@link SinkAllowlist} exact-class rules.
 */
public class JdkSinkBridgeTest {

    @Test
    public void reentrancyGuardPreventsNestedSinkCallbackRecursion() {
        final KeploySinkBridge.Handler previous = KeploySinkBridge.handler;
        final AtomicInteger threadCalls = new AtomicInteger();
        final AtomicInteger tpeCalls = new AtomicInteger();
        final AtomicInteger stpeCalls = new AtomicInteger();
        final AtomicInteger fjpCalls = new AtomicInteger();
        final AtomicInteger timerCalls = new AtomicInteger();
        final AtomicInteger vtCalls = new AtomicInteger();
        try {
            KeploySinkBridge.handler = new KeploySinkBridge.Handler() {
                @Override
                public void onThreadStart(Thread thread) {
                    int n = threadCalls.incrementAndGet();
                    assertTrue("re-entrancy depth must be active inside callback", KeploySinkBridge.isInternal());
                    // Recursive calls back into every bridge method MUST be suppressed.
                    KeploySinkBridge.onThreadStart(thread);
                    KeploySinkBridge.onVirtualThreadStart(thread);
                    KeploySinkBridge.onTpeExecute(this, thread);
                    KeploySinkBridge.onStpeDelayedExecute(this, thread);
                    KeploySinkBridge.onFjpExternalSubmit(this, thread);
                    KeploySinkBridge.onTimerSched(this, thread);
                    assertEquals("must not recurse", 1, n);
                }

                @Override
                public void onVirtualThreadStart(Thread thread) {
                    vtCalls.incrementAndGet();
                    KeploySinkBridge.onVirtualThreadStart(thread);
                }

                @Override
                public void onTpeExecute(Object executor, Object command) {
                    tpeCalls.incrementAndGet();
                    KeploySinkBridge.onTpeExecute(executor, command);
                }

                @Override
                public void onStpeDelayedExecute(Object executor, Object task) {
                    stpeCalls.incrementAndGet();
                    KeploySinkBridge.onStpeDelayedExecute(executor, task);
                }

                @Override
                public void onFjpExternalSubmit(Object pool, Object task) {
                    fjpCalls.incrementAndGet();
                    KeploySinkBridge.onFjpExternalSubmit(pool, task);
                }

                @Override
                public void onTimerSched(Object timer, Object task) {
                    timerCalls.incrementAndGet();
                    KeploySinkBridge.onTimerSched(timer, task);
                }
            };

            assertFalse(KeploySinkBridge.isInternal());
            KeploySinkBridge.onThreadStart(Thread.currentThread());
            assertFalse(KeploySinkBridge.isInternal());
            assertEquals(1, threadCalls.get());
            assertEquals(0, vtCalls.get());
            assertEquals(0, tpeCalls.get());
            assertEquals(0, stpeCalls.get());
            assertEquals(0, fjpCalls.get());
            assertEquals(0, timerCalls.get());

            KeploySinkBridge.onVirtualThreadStart(Thread.currentThread());
            KeploySinkBridge.onTpeExecute(new Object(), new Object());
            KeploySinkBridge.onStpeDelayedExecute(new Object(), new Object());
            KeploySinkBridge.onFjpExternalSubmit(new Object(), new Object());
            KeploySinkBridge.onTimerSched(new Object(), new Object());
            assertEquals(1, vtCalls.get());
            assertEquals(1, tpeCalls.get());
            assertEquals(1, stpeCalls.get());
            assertEquals(1, fjpCalls.get());
            assertEquals(1, timerCalls.get());
        } finally {
            KeploySinkBridge.handler = previous;
            assertFalse(KeploySinkBridge.isInternal());
        }
    }

    @Test
    public void agentInternalScopeAndPoolsNeverTriggerSinkHandlerOrLatch() {
        final KeploySinkBridge.Handler previous = KeploySinkBridge.handler;
        final AtomicInteger calls = new AtomicInteger();
        ExecutorService agentPool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "keploy-test-agent-pool");
            t.setDaemon(true);
            return t;
        });
        try {
            KeploySinkBridge.handler = new KeploySinkBridge.Handler() {
                @Override
                public void onThreadStart(Thread thread) {
                    calls.incrementAndGet();
                }

                @Override
                public void onVirtualThreadStart(Thread thread) {
                    calls.incrementAndGet();
                }

                @Override
                public void onTpeExecute(Object executor, Object command) {
                    calls.incrementAndGet();
                }

                @Override
                public void onStpeDelayedExecute(Object executor, Object task) {
                    calls.incrementAndGet();
                }

                @Override
                public void onFjpExternalSubmit(Object pool, Object task) {
                    calls.incrementAndGet();
                }

                @Override
                public void onTimerSched(Object timer, Object task) {
                    calls.incrementAndGet();
                }
            };

            // Nested enterInternal/exitInternal suppresses all sink notifications.
            KeploySinkBridge.enterInternal();
            try {
                KeploySinkBridge.enterInternal();
                try {
                    KeploySinkBridge.onThreadStart(Thread.currentThread());
                    KeploySinkBridge.onTpeExecute(agentPool, (Runnable) () -> { });
                    KeploySinkBridge.onStpeDelayedExecute(agentPool, new Object());
                    KeploySinkBridge.onFjpExternalSubmit(ForkJoinPool.commonPool(), new Object());
                    KeploySinkBridge.onTimerSched(new Object(), new Object());
                } finally {
                    KeploySinkBridge.exitInternal();
                }
                assertTrue("outer internal scope must still be active", KeploySinkBridge.isInternal());
                KeploySinkBridge.onThreadStart(Thread.currentThread());
            } finally {
                KeploySinkBridge.exitInternal();
            }
            assertFalse("internal depth must clear after matching exits", KeploySinkBridge.isInternal());
            assertEquals("agent-internal scope must never invoke handler", 0, calls.get());

            // Registered agent-internal pool is explicitly allowlisted at TPE/STPE sinks.
            assertFalse("unregistered plain pool must NOT be allowlisted",
                    SinkAllowlist.isAllowlistedTpeExecute(agentPool, (Runnable) () -> { }, new String[1]));
            RequestGate.registerAgentInternalPool(agentPool);
            assertTrue("registered agent-internal pool must be allowlisted at TPE sink",
                    SinkAllowlist.isAllowlistedTpeExecute(agentPool, (Runnable) () -> { }, new String[1]));
            assertTrue("registered agent-internal pool must be allowlisted at STPE sink",
                    SinkAllowlist.isAllowlistedStpeDelayedExecute(agentPool, new Object(), new String[1]));
        } finally {
            KeploySinkBridge.handler = previous;
            agentPool.shutdownNow();
        }
    }

    @Test
    public void userCallbackPoolsAndUntrackedCommonPoolAreNeverAllowlisted() {
        ExecutorService plain = Executors.newSingleThreadExecutor();
        try {
            String[] caller = new String[1];
            assertFalse("plain ThreadPoolExecutor without RequestGate.hand must NOT be allowlisted",
                    SinkAllowlist.isAllowlistedTpeExecute(plain, (Runnable) () -> { }, caller));
            assertFalse("ForkJoinPool.commonPool without RequestGate.hand must NOT be allowlisted",
                    SinkAllowlist.isAllowlistedFjpSubmit(ForkJoinPool.commonPool(), (Runnable) () -> { }, caller));
            assertFalse("plain Thread.start from test class must NOT be allowlisted",
                    SinkAllowlist.isAllowlistedThreadStart(new Thread(() -> { }), caller));
            assertFalse("plain Timer.sched from test class must NOT be allowlisted",
                    SinkAllowlist.isAllowlistedTimerSched(new Object(), new Object(), caller));

            // Inside tracked dispatch, sinks are allowed.
            RequestGate.enterTrackedDispatch();
            try {
                assertTrue(SinkAllowlist.isAllowlistedTpeExecute(plain, (Runnable) () -> { }, caller));
                assertTrue(SinkAllowlist.isAllowlistedFjpSubmit(ForkJoinPool.commonPool(), (Runnable) () -> { }, caller));
                assertTrue(SinkAllowlist.isAllowlistedThreadStart(new Thread(() -> { }), caller));
            } finally {
                RequestGate.exitTrackedDispatch();
            }
        } finally {
            plain.shutdownNow();
        }
    }

    @Test
    public void infraAllowlistContainsOnlyExactCitedZeroCallbackClassesAndExcludesUserCallbackPools() {
        ExecutorService plain = Executors.newSingleThreadExecutor();
        Thread plainThread = new Thread(() -> { });
        Runnable plainTask = () -> { };
        String[] callerOut = new String[1];
        try {
            // Behaviour rows: every PetClinic-measured zero-callback infra caller
            // passes the real SinkAllowlist.isAllowlisted* behaviour predicates.
            String[] expectedThreadCallers = {
                "com.zaxxer.hikari.pool.HikariPool",
                "com.mysql.cj.jdbc.AbandonedConnectionCleanupThread",
                "org.postgresql.util.LazyCleaner",
                "org.postgresql.util.LazyCleanerImpl",
                "org.postgresql.util.SharedTimer",
                "org.h2.util.MathUtils",
                "org.springframework.boot.autoconfigure.BackgroundPreinitializer",
                "org.springframework.boot.autoconfigure.condition.OnClassCondition$ThreadedOutcomesResolver",
                "org.springframework.boot.autoconfigure.preinitialize.BackgroundPreinitializingApplicationListener",
                "org.springframework.boot.jetty.GracefulShutdown",
                "org.springframework.boot.web.embedded.jetty.GracefulShutdown",
                "org.springframework.boot.tomcat.TomcatWebServer",
                "org.springframework.boot.tomcat.GracefulShutdown",
                "org.springframework.boot.web.embedded.tomcat.TomcatWebServer",
                "org.springframework.boot.web.embedded.tomcat.GracefulShutdown",
                "ch.qos.logback.core.AsyncAppenderBase",
            };
            assertEquals("exact count of INFRA_THREAD_CALLERS must match reviewed rows",
                    expectedThreadCallers.length, SinkAllowlist.INFRA_THREAD_CALLERS.size());
            for (String cls : expectedThreadCallers) {
                assertFalse("no package prefix wildcards allowed: " + cls, cls.endsWith(".") || cls.endsWith("*"));
                assertTrue("behaviour: cited infra thread caller must be allowed: " + cls,
                        SinkAllowlist.isAllowlistedThreadStart(plainThread, cls, callerOut));
                assertEquals(cls, callerOut[0]);
            }

            String[] expectedPoolCallers = {
                "com.zaxxer.hikari.pool.HikariPool",
                "com.mysql.cj.jdbc.AbandonedConnectionCleanupThread",
            };
            assertEquals("exact count of INFRA_POOL_CALLERS must match reviewed rows",
                    expectedPoolCallers.length, SinkAllowlist.INFRA_POOL_CALLERS.size());
            for (String cls : expectedPoolCallers) {
                assertTrue("behaviour: cited infra pool caller must be allowed at TPE: " + cls,
                        SinkAllowlist.isAllowlistedTpeExecute(plain, plainTask, cls, callerOut));
                assertTrue("behaviour: cited infra pool caller must be allowed at STPE: " + cls,
                        SinkAllowlist.isAllowlistedStpeDelayedExecute(plain, plainTask, cls, callerOut));
                assertTrue("behaviour: cited infra pool caller must be allowed at Timer: " + cls,
                        SinkAllowlist.isAllowlistedTimerSched(new Object(), plainTask, cls, callerOut));
            }

            assertEquals(1, SinkAllowlist.INFRA_TASK_CLASSES.size());
            assertTrue(SinkAllowlist.INFRA_TASK_CLASSES.contains("com.mysql.cj.jdbc.AbandonedConnectionCleanupThread"));

            // Anything that can run user Runnables, lambdas, CompletionHandlers, or
            // listeners — including previously removed entries — MUST return false
            // from every SinkAllowlist behaviour predicate!
            String[] forbidden = {
                "java.util.concurrent.ForkJoinPool",
                "java.util.concurrent.CompletableFuture",
                "org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor",
                "org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler",
                "org.springframework.core.task.SimpleAsyncTaskExecutor",
                "org.springframework.scheduling.support.DelegatingErrorHandlingRunnable",
                "org.springframework.scheduling.support.ReschedulingRunnable",
                "org.xnio.XnioWorker$DefaultThreadPoolExecutor",
                "org.jboss.threads.EnhancedQueueExecutor",
                "org.jboss.threads.ManagedThreadPoolExecutor",
                "org.jboss.threads.JBossThread",
                "org.eclipse.jetty.util.component.Graceful",
                "org.eclipse.jetty.util.VirtualThreads",
                "org.eclipse.jetty.util.thread.ThreadPool",
                "org.eclipse.jetty.util.thread.Invocable$InvocationType$1",
                "io.undertow.websockets.jsr.ServerWebSocketContainer",
                "org.springframework.http.codec.multipart.DefaultPartHttpMessageReader",
                "sun.nio.ch.AsynchronousChannelGroupImpl",
                "reactor.core.scheduler.Schedulers",
                "io.netty.util.concurrent.SingleThreadEventExecutor",
                "com.google.common.eventbus.AsyncEventBus",
                "kotlinx.coroutines.Dispatchers",
                "java.lang.reflect.Method",
            };
            for (String cls : forbidden) {
                assertFalse("behaviour: forbidden class must be rejected at Thread.start: " + cls,
                        SinkAllowlist.isAllowlistedThreadStart(plainThread, cls, callerOut));
                assertFalse("behaviour: forbidden class must be rejected at VirtualThread.start: " + cls,
                        SinkAllowlist.isAllowlistedVirtualThreadStart(plainThread, cls, callerOut));
                assertFalse("behaviour: forbidden class must be rejected at TPE.execute: " + cls,
                        SinkAllowlist.isAllowlistedTpeExecute(plain, plainTask, cls, callerOut));
                assertFalse("behaviour: forbidden class must be rejected at STPE.delayedExecute: " + cls,
                        SinkAllowlist.isAllowlistedStpeDelayedExecute(plain, plainTask, cls, callerOut));
                assertFalse("behaviour: forbidden class must be rejected at FJP.submit: " + cls,
                        SinkAllowlist.isAllowlistedFjpSubmit(ForkJoinPool.commonPool(), plainTask, cls, callerOut));
                assertFalse("behaviour: forbidden class must be rejected at Timer.sched: " + cls,
                        SinkAllowlist.isAllowlistedTimerSched(new Object(), plainTask, cls, callerOut));
                assertFalse("forbidden class must NOT be in SERVER_POOL_CLASSES: " + cls,
                        SinkAllowlist.SERVER_POOL_CLASSES.contains(cls));
                assertFalse("forbidden class must NOT be in SERVER_TASK_CLASSES: " + cls,
                        SinkAllowlist.SERVER_TASK_CLASSES.contains(cls));
                assertFalse("forbidden class must NOT be in SERVER_WORKER_THREAD_CLASSES: " + cls,
                        SinkAllowlist.SERVER_WORKER_THREAD_CLASSES.contains(cls));
                assertFalse("forbidden class must NOT be in JVM_INTERNAL_CALLER_CLASSES: " + cls,
                        SinkAllowlist.JVM_INTERNAL_CALLER_CLASSES.contains(cls));
            }
        } finally {
            plain.shutdownNow();
        }
    }

    @Test
    public void stackWalkerIsUsedOnJdk9PlusAndSurfacesDirectAndReflectiveCallers() throws Exception {
        String spec = System.getProperty("java.specification.version");
        boolean jdk9Plus = !spec.startsWith("1.");
        assertEquals("StackWalker must be active on JDK 9+ and fall back cleanly on JDK 8",
                jdk9Plus, SinkAllowlist.usesStackWalker());

        String directCaller = SinkAllowlist.firstExternalCaller();
        assertEquals("direct caller must resolve to this test class",
                JdkSinkBridgeTest.class.getName(), directCaller);

        Method m = SinkAllowlist.class.getDeclaredMethod("firstExternalCaller");
        m.setAccessible(true);
        String reflectiveCaller = (String) m.invoke(null);
        assertNotNull("reflective caller must not be null", reflectiveCaller);
        assertFalse("reflective caller must never be allowlisted: " + reflectiveCaller,
                SinkAllowlist.isAllowlistedThreadStartCaller(reflectiveCaller));
    }

    public static boolean isTrackedDispatchActiveForTest() {
        return RequestGate.isTrackedDispatchActive();
    }

    @Test
    public void asyncContextInterfaceHookWrapsJavaxJakartaAndTransitiveSubclasses() throws Exception {
        final ServerEntries transformer = new ServerEntries(true);
        final byte[] jakartaIface = generateMarkerInterface("jakarta/servlet/AsyncContext");
        final byte[] javaxImpl = generateAsyncContextImpl(
                "org/example/synthetic/JavaxAsyncCtxImpl", "java/lang/Object",
                new String[] {"javax/servlet/AsyncContext"});
        final byte[] jakartaBase = generateAsyncContextBase(
                "org/example/synthetic/JakartaBaseAsyncCtx", "java/lang/Object",
                new String[] {"jakarta/servlet/AsyncContext"});
        final byte[] jakartaSub = generateAsyncContextImpl(
                "org/example/synthetic/JakartaSubAsyncCtx", "org/example/synthetic/JakartaBaseAsyncCtx",
                null);

        final byte[][] transformedJavax = {null};
        final byte[][] transformedJakartaSub = {null};
        java.util.Set<String> savedUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
        ClassLoader cl = new ClassLoader(JdkSinkBridgeTest.class.getClassLoader()) {
            @Override
            public java.io.InputStream getResourceAsStream(String name) {
                if ("jakarta/servlet/AsyncContext.class".equals(name)) {
                    return new java.io.ByteArrayInputStream(jakartaIface);
                }
                if ("org/example/synthetic/JakartaBaseAsyncCtx.class".equals(name)) {
                    return new java.io.ByteArrayInputStream(jakartaBase);
                }
                return super.getResourceAsStream(name);
            }

            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                String internal = name.replace('.', '/');
                byte[] raw;
                if ("jakarta/servlet/AsyncContext".equals(internal)) {
                    raw = jakartaIface;
                } else if ("org/example/synthetic/JavaxAsyncCtxImpl".equals(internal)) {
                    raw = javaxImpl;
                } else if ("org/example/synthetic/JakartaBaseAsyncCtx".equals(internal)) {
                    raw = jakartaBase;
                } else if ("org/example/synthetic/JakartaSubAsyncCtx".equals(internal)) {
                    raw = jakartaSub;
                } else {
                    throw new ClassNotFoundException(name);
                }
                byte[] out = transformer.transform(this, internal, null,
                        JdkSinkBridgeTest.class.getProtectionDomain(), raw);
                if ("org/example/synthetic/JavaxAsyncCtxImpl".equals(internal)) {
                    transformedJavax[0] = out;
                } else if ("org/example/synthetic/JakartaSubAsyncCtx".equals(internal)) {
                    transformedJakartaSub[0] = out;
                }
                byte[] effective = out != null ? out : raw;
                return defineClass(name, effective, 0, effective.length);
            }
        };

        Class<?> javaxCls = cl.loadClass("org.example.synthetic.JavaxAsyncCtxImpl");
        Class<?> jakartaSubCls = cl.loadClass("org.example.synthetic.JakartaSubAsyncCtx");
        assertNotNull("javax AsyncContext impl must be transformed by interface", transformedJavax[0]);
        assertNotNull("transitive jakarta AsyncContext subclass must be transformed by interface",
                transformedJakartaSub[0]);

        boolean savedLatch = KeployDedupAgent.observedPreCapturedUntrackedExecutor.get();
        KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
        try {
            // 1. Inside an armed window: AsyncContext.start(r) holds the window open until r finishes!
            RequestGate.open("ac-unit-1", null);
            Object reqToken = RequestGate.enter();
            final CountDownLatch taskStarted = new CountDownLatch(1);
            final CountDownLatch releaseTask = new CountDownLatch(1);
            final AtomicBoolean trackedDuringStart = new AtomicBoolean(false);
            final AtomicReference<Thread> workerRef = new AtomicReference<>();

            Object javaxInst = javaxCls.getDeclaredConstructor(AtomicBoolean.class, AtomicReference.class)
                    .newInstance(trackedDuringStart, workerRef);
            javaxCls.getMethod("start", Runnable.class).invoke(javaxInst, (Runnable) () -> {
                taskStarted.countDown();
                try {
                    releaseTask.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            RequestGate.exit(reqToken);
            assertTrue("tracked dispatch must be active inside keploy$async$start", trackedDuringStart.get());
            assertTrue("async task started", taskStarted.await(5, TimeUnit.SECONDS));
            assertEquals("window must stay open (running == 1) while AsyncContext.start task runs",
                    1, RequestGate.running());
            assertFalse("short await while AsyncContext.start task runs must cut",
                    RequestGate.await(TimeUnit.MILLISECONDS.toNanos(40)));
            releaseTask.countDown();
            if (workerRef.get() != null) {
                workerRef.get().join(5000);
            }

            // 2. Transitive jakarta subclass: normal in-window completion drains cleanly,
            //    and throwing from start(r) releases permit via dropped()!
            RequestGate.open("ac-unit-throw", null);
            Object reqToken2 = RequestGate.enter();
            Object jakartaInst = jakartaSubCls.getDeclaredConstructor(AtomicBoolean.class, AtomicReference.class)
                    .newInstance(new AtomicBoolean(), new AtomicReference<Thread>());
            jakartaSubCls.getField("throwOnStart").setBoolean(jakartaInst, true);
            boolean threw = false;
            try {
                jakartaSubCls.getMethod("start", Runnable.class).invoke(jakartaInst, (Runnable) () -> { });
            } catch (java.lang.reflect.InvocationTargetException ite) {
                threw = ite.getCause() instanceof IllegalStateException;
            }
            assertTrue("start() failure must propagate", threw);
            RequestGate.exit(reqToken2);
            assertEquals("dropped() must release permit immediately on exception", 0, RequestGate.running());
            assertTrue("dropped() must let window finish cleanly when AsyncContext.start throws",
                    RequestGate.await(TimeUnit.MILLISECONDS.toNanos(500)));

            // 3. Outside any window: AsyncContext.start(r) latches asyncExecutors=false!
            assertFalse("must not have latched yet", KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            Object outsideInst = jakartaSubCls.getDeclaredConstructor(AtomicBoolean.class, AtomicReference.class)
                    .newInstance(new AtomicBoolean(), new AtomicReference<Thread>());
            AtomicReference<Thread> outsideWorker = new AtomicReference<>();
            jakartaSubCls.getField("workerRef").set(outsideInst, outsideWorker);
            jakartaSubCls.getMethod("start", Runnable.class).invoke(outsideInst, (Runnable) () -> { });
            if (outsideWorker.get() != null) {
                outsideWorker.get().join(5000);
            }
            assertTrue("AsyncContext.start outside any window must latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
        } finally {
            RequestGate.disarm();
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(savedLatch);
            ServerEntries.restoreUnhookedAsyncDispatchers(savedUnhooked);
        }
    }

    private static byte[] generateMarkerInterface(String internalName) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE,
                internalName, null, "java/lang/Object", null);
        cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "start", "(Ljava/lang/Runnable;)V", null, null)
                .visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateAsyncContextBase(String internalName, String superName, String[] interfaces) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                internalName, null, superName, interfaces);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateAsyncContextImpl(String internalName, String superName, String[] interfaces) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, superName, interfaces);
        cw.visitField(Opcodes.ACC_PUBLIC, "trackedDuringStart", "Ljava/util/concurrent/atomic/AtomicBoolean;",
                null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PUBLIC, "workerRef", "Ljava/util/concurrent/atomic/AtomicReference;",
                null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PUBLIC, "throwOnStart", "Z", null, null).visitEnd();

        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>",
                "(Ljava/util/concurrent/atomic/AtomicBoolean;Ljava/util/concurrent/atomic/AtomicReference;)V",
                null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitVarInsn(Opcodes.ALOAD, 1);
        init.visitFieldInsn(Opcodes.PUTFIELD, internalName, "trackedDuringStart",
                "Ljava/util/concurrent/atomic/AtomicBoolean;");
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitVarInsn(Opcodes.ALOAD, 2);
        init.visitFieldInsn(Opcodes.PUTFIELD, internalName, "workerRef",
                "Ljava/util/concurrent/atomic/AtomicReference;");
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        // public void start(Runnable r) {
        //   trackedDuringStart.set(RequestGate.isTrackedDispatchActive());
        //   if (throwOnStart) throw new IllegalStateException("boom");
        //   Thread t = new Thread(r, "synthetic-async-ctx");
        //   workerRef.set(t);
        //   t.start();
        // }
        MethodVisitor start = cw.visitMethod(Opcodes.ACC_PUBLIC, "start", "(Ljava/lang/Runnable;)V", null, null);
        start.visitCode();
        start.visitVarInsn(Opcodes.ALOAD, 0);
        start.visitFieldInsn(Opcodes.GETFIELD, internalName, "trackedDuringStart",
                "Ljava/util/concurrent/atomic/AtomicBoolean;");
        start.visitMethodInsn(Opcodes.INVOKESTATIC, "io/keploy/dedup/JdkSinkBridgeTest",
                "isTrackedDispatchActiveForTest", "()Z", false);
        start.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/concurrent/atomic/AtomicBoolean",
                "set", "(Z)V", false);

        org.objectweb.asm.Label noThrow = new org.objectweb.asm.Label();
        start.visitVarInsn(Opcodes.ALOAD, 0);
        start.visitFieldInsn(Opcodes.GETFIELD, internalName, "throwOnStart", "Z");
        start.visitJumpInsn(Opcodes.IFEQ, noThrow);
        start.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
        start.visitInsn(Opcodes.DUP);
        start.visitLdcInsn("boom");
        start.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException",
                "<init>", "(Ljava/lang/String;)V", false);
        start.visitInsn(Opcodes.ATHROW);

        start.visitLabel(noThrow);
        start.visitTypeInsn(Opcodes.NEW, "java/lang/Thread");
        start.visitInsn(Opcodes.DUP);
        start.visitVarInsn(Opcodes.ALOAD, 1);
        start.visitLdcInsn("synthetic-async-ctx");
        start.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Thread",
                "<init>", "(Ljava/lang/Runnable;Ljava/lang/String;)V", false);
        start.visitVarInsn(Opcodes.ASTORE, 2);
        start.visitVarInsn(Opcodes.ALOAD, 0);
        start.visitFieldInsn(Opcodes.GETFIELD, internalName, "workerRef",
                "Ljava/util/concurrent/atomic/AtomicReference;");
        start.visitVarInsn(Opcodes.ALOAD, 2);
        start.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/concurrent/atomic/AtomicReference",
                "set", "(Ljava/lang/Object;)V", false);
        start.visitVarInsn(Opcodes.ALOAD, 2);
        start.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Thread", "start", "()V", false);
        start.visitInsn(Opcodes.RETURN);
        start.visitMaxs(0, 0);
        start.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    public void asyncContextHookFailsClosedWhenLoaderCannotSeeRequestGate() {
        final ServerEntries transformer = new ServerEntries(true);
        final byte[] javaxImpl = generateAsyncContextImpl(
                "org/example/isolated/IsolatedJavaxAsyncCtx", "java/lang/Object",
                new String[] {"javax/servlet/AsyncContext"});
        final byte[] jakartaImpl = generateAsyncContextImpl(
                "org/example/isolated/IsolatedJakartaAsyncCtx", "java/lang/Object",
                new String[] {"jakarta/servlet/AsyncContext"});
        ClassLoader isolatedLoader = new ClassLoader(null) { };
        java.util.Set<String> savedUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
        try {
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            assertFalse("fresh asyncHookFailed must be false", ServerEntries.hadAsyncHookFailure());
            byte[] outJavax = transformer.transform(isolatedLoader,
                    "org/example/isolated/IsolatedJavaxAsyncCtx", null, null, javaxImpl);
            assertEquals("unaccessible loader must leave bytecode untouched", null, outJavax);
            assertTrue("javax AsyncContext in loader without RequestGate must set hadAsyncHookFailure()",
                    ServerEntries.hadAsyncHookFailure());

            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            byte[] outJakarta = transformer.transform(isolatedLoader,
                    "org/example/isolated/IsolatedJakartaAsyncCtx", null, null, jakartaImpl);
            assertEquals("unaccessible loader must leave jakarta bytecode untouched", null, outJakarta);
            assertTrue("jakarta AsyncContext in loader without RequestGate must set hadAsyncHookFailure()",
                    ServerEntries.hadAsyncHookFailure());
        } finally {
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(savedUnhooked);
        }
    }

    @Test
    public void jvmInternalAndServerAllowlistEntriesHaveExplicitBehaviourRows() throws Exception {
        ExecutorService plain = Executors.newSingleThreadExecutor();
        Thread plainThread = new Thread(() -> { });
        Runnable plainTask = () -> { };
        String[] callerOut = new String[1];
        try {
            // 1. JVM_INTERNAL_CALLER_CLASSES (exact count + behaviour at Thread/TPE/STPE/Timer sinks).
            String[] expectedJvmCallers = {
                "java.lang.ApplicationShutdownHooks",
                "java.lang.ProcessHandleImpl",
                "java.lang.ProcessImpl",
                "java.lang.UNIXProcess",
                "jdk.internal.ref.CleanerImpl",
                "jdk.internal.ref.CleanerFactory",
                "sun.misc.Cleaner",
                "java.lang.ref.Cleaner",
                "java.util.logging.LogManager",
                "sun.net.www.http.KeepAliveCache",
                "sun.net.www.http.KeepAliveCache$1",
                "java.lang.VirtualThread",
                "java.util.concurrent.DelayScheduler",
                "jdk.internal.misc.Signal",
                "sun.misc.Signal",
            };
            assertEquals("exact count of JVM_INTERNAL_CALLER_CLASSES",
                    expectedJvmCallers.length, SinkAllowlist.JVM_INTERNAL_CALLER_CLASSES.size());
            for (String cls : expectedJvmCallers) {
                assertFalse("no package wildcards: " + cls, cls.endsWith(".") || cls.endsWith("*"));
                assertTrue("behaviour: JVM caller allowed at Thread.start: " + cls,
                        SinkAllowlist.isAllowlistedThreadStart(plainThread, cls, callerOut));
                assertEquals(cls, callerOut[0]);
                assertTrue("behaviour: JVM caller allowed at TPE.execute: " + cls,
                        SinkAllowlist.isAllowlistedTpeExecute(plain, plainTask, cls, callerOut));
                assertTrue("behaviour: JVM caller allowed at STPE.delayedExecute: " + cls,
                        SinkAllowlist.isAllowlistedStpeDelayedExecute(plain, plainTask, cls, callerOut));
                assertTrue("behaviour: JVM caller allowed at Timer.sched: " + cls,
                        SinkAllowlist.isAllowlistedTimerSched(new Object(), plainTask, cls, callerOut));
            }
            assertTrue("behaviour: java.lang.VirtualThread allowed at FJP.submit",
                    SinkAllowlist.isAllowlistedFjpSubmit(ForkJoinPool.commonPool(), plainTask,
                            "java.lang.VirtualThread", callerOut));

            // 2. JVM_INTERNAL_THREAD_CLASSES (exact count + zero wildcards).
            String[] expectedJvmThreads = {
                "java.lang.ref.Reference$ReferenceHandler",
                "java.lang.ref.Finalizer$FinalizerThread",
                "jdk.internal.ref.CleanerImpl$InnocuousThread",
                "jdk.internal.misc.InnocuousThread",
                "sun.misc.InnocuousThread",
                "jdk.internal.misc.CarrierThread",
                "java.util.logging.LogManager$Cleaner",
            };
            assertEquals("exact count of JVM_INTERNAL_THREAD_CLASSES",
                    expectedJvmThreads.length, SinkAllowlist.JVM_INTERNAL_THREAD_CLASSES.size());
            for (String cls : expectedJvmThreads) {
                assertTrue("expected JVM thread class: " + cls,
                        SinkAllowlist.JVM_INTERNAL_THREAD_CLASSES.contains(cls));
                assertFalse("no package wildcards: " + cls, cls.endsWith(".") || cls.endsWith("*"));
            }

            // 3. SERVER_THREAD_START_CALLERS (exact count + behaviour at Thread.start).
            String[] expectedServerThreadCallers = {
                "org.apache.tomcat.util.net.AbstractEndpoint",
                "org.apache.tomcat.util.net.NioEndpoint",
                "org.apache.tomcat.util.net.Nio2Endpoint",
                "org.apache.tomcat.util.net.AprEndpoint",
                "org.apache.tomcat.util.threads.ThreadPoolExecutor",
                "org.apache.tomcat.util.threads.ScheduledThreadPoolExecutor",
                "org.apache.catalina.core.StandardServer",
                "org.apache.catalina.core.ContainerBase",
                "org.apache.catalina.startup.Catalina",
                "org.apache.juli.AsyncFileHandler$LoggerExecutorService",
                "org.eclipse.jetty.util.thread.QueuedThreadPool",
                "org.eclipse.jetty.util.thread.ScheduledExecutorScheduler",
                "org.eclipse.jetty.util.thread.ExecutorThreadPool",
                "org.eclipse.jetty.util.thread.TimerScheduler",
                "org.xnio.nio.NioXnioWorker",
                "org.xnio.XnioWorker",
                "org.quartz.simpl.SimpleThreadPool",
                "org.quartz.core.QuartzScheduler",
            };
            assertEquals("exact count of SERVER_THREAD_START_CALLERS",
                    expectedServerThreadCallers.length, SinkAllowlist.SERVER_THREAD_START_CALLERS.size());
            for (String cls : expectedServerThreadCallers) {
                assertFalse("no package wildcards: " + cls, cls.endsWith(".") || cls.endsWith("*"));
                assertTrue("behaviour: server thread caller allowed at Thread.start: " + cls,
                        SinkAllowlist.isAllowlistedThreadStart(plainThread, cls, callerOut));
                assertEquals(cls, callerOut[0]);
            }

            // 4. SERVER_POOL_CALLERS (exact count + behaviour at TPE & STPE).
            String[] expectedServerPoolCallers = {
                "org.apache.tomcat.util.net.AbstractEndpoint",
                "org.apache.tomcat.util.net.NioEndpoint",
                "org.apache.tomcat.util.net.Nio2Endpoint",
                "org.apache.tomcat.util.net.AprEndpoint",
                "org.apache.tomcat.util.threads.ScheduledThreadPoolExecutor",
                "org.apache.catalina.core.StandardServer",
                "org.apache.catalina.core.ContainerBase",
                "org.eclipse.jetty.util.thread.ScheduledExecutorScheduler",
                "org.eclipse.jetty.util.thread.ExecutorThreadPool",
                "org.xnio.XnioWorker",
            };
            assertEquals("exact count of SERVER_POOL_CALLERS",
                    expectedServerPoolCallers.length, SinkAllowlist.SERVER_POOL_CALLERS.size());
            for (String cls : expectedServerPoolCallers) {
                assertFalse("no package wildcards: " + cls, cls.endsWith(".") || cls.endsWith("*"));
                assertTrue("behaviour: server pool caller allowed at TPE: " + cls,
                        SinkAllowlist.isAllowlistedTpeExecute(plain, plainTask, cls, callerOut));
                assertTrue("behaviour: server pool caller allowed at STPE: " + cls,
                        SinkAllowlist.isAllowlistedStpeDelayedExecute(plain, plainTask, cls, callerOut));
            }

            // 5. VirtualThread & TimerScheduler server caller behaviour rows.
            assertTrue("behaviour: Tomcat VirtualThreadExecutor allowed at VirtualThread.start",
                    SinkAllowlist.isAllowlistedVirtualThreadStart(plainThread,
                            "org.apache.tomcat.util.threads.VirtualThreadExecutor", callerOut));
            assertTrue("behaviour: Tomcat StandardVirtualThreadExecutor allowed at VirtualThread.start",
                    SinkAllowlist.isAllowlistedVirtualThreadStart(plainThread,
                            "org.apache.catalina.core.StandardVirtualThreadExecutor", callerOut));
            assertTrue("behaviour: Jetty TimerScheduler allowed at Timer.sched",
                    SinkAllowlist.isAllowlistedTimerSched(new Object(), plainTask,
                            "org.eclipse.jetty.util.thread.TimerScheduler", callerOut));

            // 6. Real server worker Thread, pool, and JobGate-hooked task instances behave as allowlisted.
            Thread tomcatTaskThread = new org.apache.tomcat.util.threads.TaskThread(
                    Thread.currentThread().getThreadGroup(), plainTask, "test-task-thread");
            assertTrue("behaviour: Tomcat TaskThread allowed at Thread.start even from test caller",
                    SinkAllowlist.isAllowlistedThreadStart(tomcatTaskThread, JdkSinkBridgeTest.class.getName(),
                            callerOut));

            org.apache.tomcat.util.threads.ThreadPoolExecutor tomcatPool =
                    new org.apache.tomcat.util.threads.ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                            new org.apache.tomcat.util.threads.TaskQueue());
            java.util.concurrent.ScheduledExecutorService delegateSched = Executors.newSingleThreadScheduledExecutor();
            org.apache.tomcat.util.threads.ScheduledThreadPoolExecutor tomcatSched =
                    new org.apache.tomcat.util.threads.ScheduledThreadPoolExecutor(delegateSched);
            try {
                assertTrue("behaviour: Tomcat ThreadPoolExecutor allowed at TPE.execute",
                        SinkAllowlist.isAllowlistedTpeExecute(tomcatPool, plainTask,
                                JdkSinkBridgeTest.class.getName(), callerOut));
                assertTrue("behaviour: Tomcat ScheduledThreadPoolExecutor allowed at STPE.delayedExecute",
                        SinkAllowlist.isAllowlistedStpeDelayedExecute(tomcatSched, plainTask,
                                JdkSinkBridgeTest.class.getName(), callerOut));
            } finally {
                tomcatPool.shutdownNow();
                tomcatSched.shutdownNow();
                delegateSched.shutdownNow();
            }

            Runnable schedMethodRunnable = new org.springframework.scheduling.support.ScheduledMethodRunnable(
                    this, JdkSinkBridgeTest.class.getMethod("unarmedHandOffOutsideWindowLatchesAsyncExecutorsFalse"));
            assertTrue("behaviour: JobGate-hooked ScheduledMethodRunnable allowed at TPE & STPE",
                    SinkAllowlist.isAllowlistedTpeExecute(plain, schedMethodRunnable,
                            JdkSinkBridgeTest.class.getName(), callerOut));
            assertTrue("behaviour: JobGate-hooked ScheduledMethodRunnable allowed at STPE",
                    SinkAllowlist.isAllowlistedStpeDelayedExecute(plain, schedMethodRunnable,
                            JdkSinkBridgeTest.class.getName(), callerOut));

            // Pin exact sizes of SERVER_WORKER_THREAD_CLASSES, SERVER_POOL_CLASSES, SERVER_TASK_CLASSES.
            assertEquals(7, SinkAllowlist.SERVER_WORKER_THREAD_CLASSES.size());
            assertEquals(3, SinkAllowlist.SERVER_POOL_CLASSES.size());
            assertEquals(9, SinkAllowlist.SERVER_TASK_CLASSES.size());
        } finally {
            plain.shutdownNow();
        }
    }

    @Test
    public void unarmedHandOffOutsideWindowLatchesAsyncExecutorsFalse() {
        boolean savedLatch = KeployDedupAgent.observedPreCapturedUntrackedExecutor.get();
        KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
        RequestGate.disarm();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            assertFalse("fresh state must not be latched", KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            RequestGate.hand(pool, (Runnable) () -> { });
            assertTrue("unarmed RequestGate.hand(pool, task) must latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
        } finally {
            pool.shutdownNow();
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(savedLatch);
        }
    }

    @Test
    public void xnioWorkerExecuteHookTracksInWindowAndFailsClosedOutsideWindowAndOnUnreadableLoader() throws Exception {
        final ServerEntries transformer = new ServerEntries(true);
        final byte[] rawWorker = generateSyntheticXnioWorker();
        final byte[][] transformed = {null};
        java.util.Set<String> savedUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
        ClassLoader cl = new ClassLoader(JdkSinkBridgeTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if ("org.xnio.XnioWorker".equals(name)) {
                    Class<?> found = findLoadedClass(name);
                    if (found == null) {
                        found = findClass(name);
                    }
                    if (resolve) {
                        resolveClass(found);
                    }
                    return found;
                }
                return super.loadClass(name, resolve);
            }

            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (!"org.xnio.XnioWorker".equals(name)) {
                    throw new ClassNotFoundException(name);
                }
                byte[] out = transformer.transform(this, "org/xnio/XnioWorker", null,
                        JdkSinkBridgeTest.class.getProtectionDomain(), rawWorker);
                transformed[0] = out;
                byte[] effective = out != null ? out : rawWorker;
                return defineClass(name, effective, 0, effective.length);
            }
        };

        Class<?> workerCls = cl.loadClass("org.xnio.XnioWorker");
        assertNotNull("org.xnio.XnioWorker.execute(Runnable) must be instrumented", transformed[0]);
        assertTrue("transformed XnioWorker must carry keploy$async$execute",
                ServerEntries.carriesXnioWorkerExecuteChange(transformed[0]));

        boolean savedLatch = KeployDedupAgent.observedPreCapturedUntrackedExecutor.get();
        KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
        try {
            // 1. Inside an armed window: execute(r) wraps r in Hand, activates tracked dispatch,
            //    and keeps window.running == 1 until r completes.
            RequestGate.open("xnio-unit-1", null);
            Object reqToken = RequestGate.enter();
            final AtomicBoolean trackedDuringExecute = new AtomicBoolean(false);
            final AtomicReference<Runnable> capturedTask = new AtomicReference<>();
            final AtomicBoolean throwOnExecute = new AtomicBoolean(false);
            Object worker = workerCls.getDeclaredConstructor(AtomicBoolean.class, AtomicReference.class,
                    AtomicBoolean.class).newInstance(trackedDuringExecute, capturedTask, throwOnExecute);
            Method execMethod = workerCls.getMethod("execute", Runnable.class);

            final AtomicBoolean ran = new AtomicBoolean(false);
            execMethod.invoke(worker, (Runnable) () -> ran.set(true));
            RequestGate.exit(reqToken);

            assertTrue("tracked dispatch must be active inside XnioWorker.execute in-window",
                    trackedDuringExecute.get());
            assertFalse("tracked dispatch must exit cleanly after execute returns",
                    RequestGate.isTrackedDispatchActive());
            assertNotNull("task must reach keploy$async$execute", capturedTask.get());
            assertTrue("task must be wrapped in RequestGate.Hand",
                    RequestGate.isTrackedTask(capturedTask.get()));
            assertEquals("window must stay open until XnioWorker task completes",
                    1, RequestGate.running());
            capturedTask.get().run();
            assertTrue("wrapped runnable must execute", ran.get());
            assertEquals("window must drain once XnioWorker task completes",
                    0, RequestGate.running());

            // 2. Idempotence: passing an already-wrapped AsyncContext.start task does not double-count.
            reqToken = RequestGate.enter();
            Runnable acWrapped = RequestGate.handAsyncContext(() -> { });
            capturedTask.set(null);
            trackedDuringExecute.set(false);
            execMethod.invoke(worker, acWrapped);
            RequestGate.exit(reqToken);
            assertSame("already-wrapped Hand must not be double-wrapped", acWrapped, capturedTask.get());
            assertTrue("already-wrapped Hand must activate tracked dispatch", trackedDuringExecute.get());
            assertEquals("idempotent dispatch must hold exactly 1 permit", 1, RequestGate.running());
            capturedTask.get().run();
            assertEquals("window must drain after idempotent task runs", 0, RequestGate.running());

            // 3. RejectedExecutionException inside keploy$async$execute releases permit & exits tracked dispatch.
            reqToken = RequestGate.enter();
            throwOnExecute.set(true);
            try {
                execMethod.invoke(worker, (Runnable) () -> { });
                fail("expected RuntimeException from keploy$async$execute");
            } catch (java.lang.reflect.InvocationTargetException expected) {
                assertTrue(expected.getCause() instanceof IllegalStateException);
            } finally {
                throwOnExecute.set(false);
                RequestGate.exit(reqToken);
            }
            assertFalse("tracked dispatch must exit on throw", RequestGate.isTrackedDispatchActive());
            assertEquals("dropped permit must be released on throw", 0, RequestGate.running());
            RequestGate.await(1000);

            // 4. Armed outside any window: execute(r) latches asyncExecutors=false and does NOT enter tracked dispatch.
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            trackedDuringExecute.set(false);
            capturedTask.set(null);
            execMethod.invoke(worker, (Runnable) () -> { });
            assertFalse("outside-window XnioWorker.execute must NOT enter tracked dispatch",
                    trackedDuringExecute.get());
            assertFalse("outside-window XnioWorker.execute must NOT wrap in Hand",
                    RequestGate.isTrackedTask(capturedTask.get()));
            assertTrue("outside-window XnioWorker.execute must latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());

            // 5. Unarmed inside RequestGate.enter() (server request dispatch before collector connects):
            //    enters tracked dispatch WITHOUT latching asyncExecutors=false; outside RequestGate.enter() latches!
            RequestGate.disarm();
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            Object unarmedTok = RequestGate.enter();
            trackedDuringExecute.set(false);
            try {
                execMethod.invoke(worker, (Runnable) () -> { });
            } finally {
                RequestGate.exit(unarmedTok);
            }
            assertTrue("unarmed inside server request must enter tracked dispatch",
                    trackedDuringExecute.get());
            assertFalse("unarmed inside server request must NOT latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());

            trackedDuringExecute.set(false);
            execMethod.invoke(worker, (Runnable) () -> { });
            assertFalse("unarmed outside request must NOT enter tracked dispatch",
                    trackedDuringExecute.get());
            assertTrue("unarmed outside request must latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());

            // 6. Fail-closed when loader cannot access RequestGate.
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ClassLoader isolatedLoader = new ClassLoader(null) { };
            assertNull("isolated loader cannot access RequestGate",
                    transformer.transform(isolatedLoader, "org/xnio/XnioWorker", null, null, rawWorker));
            assertTrue("inaccessible XnioWorker loader must set hadAsyncHookFailure()",
                    ServerEntries.hadAsyncHookFailure());
        } finally {
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(savedUnhooked);
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(savedLatch);
            RequestGate.disarm();
        }
    }

    @Test
    public void undertowSessionExpiryXnioDispatchAllowsOnlyExactOwnedCancelTaskAndFailsClosedOtherwise()
            throws Exception {
        final ServerEntries transformer = new ServerEntries(true);
        final byte[] rawWorker = generateSyntheticXnioWorker();
        final java.util.Set<String> childDefined = new java.util.HashSet<>(java.util.Arrays.asList(
                "org.xnio.XnioWorker",
                "org.example.ForgedExpiryTask",
                "io.undertow.server.session.InMemorySessionManager$SessionImpl",
                "io.undertow.server.session.InMemorySessionManager$SessionImpl$1",
                "io.undertow.server.session.InMemorySessionManager$SessionImpl$2",
                "io.undertow.server.session.InMemorySessionManager$SessionImpl$2$1"
        ));
        java.util.Set<String> savedUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
        ClassLoader cl = new ClassLoader(JdkSinkBridgeTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (childDefined.contains(name)) {
                    Class<?> found = findLoadedClass(name);
                    if (found == null) {
                        found = findClass(name);
                    }
                    if (resolve) {
                        resolveClass(found);
                    }
                    return found;
                }
                return super.loadClass(name, resolve);
            }

            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                if ("org.xnio.XnioWorker".equals(name)) {
                    byte[] out = transformer.transform(this, "org/xnio/XnioWorker", null,
                            JdkSinkBridgeTest.class.getProtectionDomain(), rawWorker);
                    byte[] effective = out != null ? out : rawWorker;
                    return defineClass(name, effective, 0, effective.length);
                }
                if ("org.example.ForgedExpiryTask".equals(name)) {
                    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
                    cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "org/example/ForgedExpiryTask", null,
                            "java/lang/Object", new String[]{"java/lang/Runnable"});
                    cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "this$1", "Ljava/lang/Object;", null, null)
                            .visitEnd();
                    MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/lang/Object;)V",
                            null, null);
                    ctor.visitCode();
                    ctor.visitVarInsn(Opcodes.ALOAD, 0);
                    ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
                    ctor.visitVarInsn(Opcodes.ALOAD, 0);
                    ctor.visitVarInsn(Opcodes.ALOAD, 1);
                    ctor.visitFieldInsn(Opcodes.PUTFIELD, "org/example/ForgedExpiryTask", "this$1",
                            "Ljava/lang/Object;");
                    ctor.visitInsn(Opcodes.RETURN);
                    ctor.visitMaxs(0, 0);
                    ctor.visitEnd();
                    MethodVisitor run = cw.visitMethod(Opcodes.ACC_PUBLIC, "run", "()V", null, null);
                    run.visitCode();
                    run.visitInsn(Opcodes.RETURN);
                    run.visitMaxs(0, 0);
                    run.visitEnd();
                    cw.visitEnd();
                    byte[] bytes = cw.toByteArray();
                    return defineClass(name, bytes, 0, bytes.length);
                }
                if (childDefined.contains(name)) {
                    String res = name.replace('.', '/') + ".class";
                    try (java.io.InputStream in = JdkSinkBridgeTest.class.getClassLoader().getResourceAsStream(res)) {
                        if (in == null) {
                            throw new ClassNotFoundException(name);
                        }
                        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                        byte[] chunk = new byte[4096];
                        int n;
                        while ((n = in.read(chunk)) >= 0) {
                            buf.write(chunk, 0, n);
                        }
                        byte[] bytes = buf.toByteArray();
                        return defineClass(name, bytes, 0, bytes.length);
                    } catch (java.io.IOException e) {
                        throw new ClassNotFoundException(name, e);
                    }
                }
                throw new ClassNotFoundException(name);
            }
        };

        Class<?> workerCls = cl.loadClass("org.xnio.XnioWorker");
        Class<?> sessionImplCls = cl.loadClass("io.undertow.server.session.InMemorySessionManager$SessionImpl");
        Class<?> cancelTaskCls = cl.loadClass("io.undertow.server.session.InMemorySessionManager$SessionImpl$2");
        Class<?> workerTaskCls = cl.loadClass("io.undertow.server.session.InMemorySessionManager$SessionImpl$2$1");

        final AtomicBoolean trackedDuringExecute = new AtomicBoolean(false);
        final AtomicReference<Runnable> capturedTask = new AtomicReference<>();
        final AtomicBoolean throwOnExecute = new AtomicBoolean(false);
        Object ownWorker = workerCls.getDeclaredConstructor(AtomicBoolean.class, AtomicReference.class,
                AtomicBoolean.class).newInstance(trackedDuringExecute, capturedTask, throwOnExecute);
        Object foreignWorker = workerCls.getDeclaredConstructor(AtomicBoolean.class, AtomicReference.class,
                AtomicBoolean.class).newInstance(new AtomicBoolean(), new AtomicReference<Runnable>(),
                new AtomicBoolean());
        Method execMethod = workerCls.getMethod("execute", Runnable.class);

        java.lang.reflect.Constructor<?> sessionCtor = sessionImplCls.getDeclaredConstructor(
                io.undertow.server.session.InMemorySessionManager.class,
                io.undertow.server.session.SessionConfig.class,
                org.xnio.XnioIoThread.class,
                workerCls,
                int.class);
        sessionCtor.setAccessible(true);
        Object session = sessionCtor.newInstance(null, null, null, ownWorker, Integer.valueOf(-1));
        java.lang.reflect.Field cancelTaskField = sessionImplCls.getDeclaredField("cancelTask");
        cancelTaskField.setAccessible(true);
        Runnable cancelTask = (Runnable) cancelTaskField.get(session);
        assertEquals("io.undertow.server.session.InMemorySessionManager$SessionImpl$2",
                cancelTask.getClass().getName());

        java.lang.reflect.Constructor<?> workerTaskCtor = workerTaskCls.getDeclaredConstructor(cancelTaskCls);
        workerTaskCtor.setAccessible(true);
        Runnable realWorkerTask = (Runnable) workerTaskCtor.newInstance(cancelTask);

        boolean savedLatch = KeployDedupAgent.observedPreCapturedUntrackedExecutor.get();
        KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
        try {
            // 1. Armed outside any request window: real SessionImpl$2#run() dispatching
            //    SessionImpl$2$1 onto its own XnioWorker enters tracked dispatch (so internal
            //    XNIO queue/thread sinks stay clean) WITHOUT latching asyncExecutors=false and
            //    WITHOUT wrapping in a Hand permit.
            RequestGate.open("xnio-expiry-1", null);
            RequestGate.await(1000);
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            trackedDuringExecute.set(false);
            capturedTask.set(null);

            cancelTask.run();

            assertTrue("verified Undertow session expiry must enter tracked dispatch inside XnioWorker.execute",
                    trackedDuringExecute.get());
            assertFalse("tracked dispatch must exit cleanly after XnioWorker.execute returns",
                    RequestGate.isTrackedDispatchActive());
            assertNotNull("expiry task must reach keploy$async$execute", capturedTask.get());
            assertFalse("expiry background wrapper must NOT carry a RequestGate.Hand permit",
                    RequestGate.isTrackedTask(capturedTask.get()));
            assertFalse("verified Undertow session expiry must NOT latch asyncExecutors=false (armed)",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());

            // 2. Unarmed outside any request: real SessionImpl$2#run() also stays clean.
            RequestGate.disarm();
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            trackedDuringExecute.set(false);
            capturedTask.set(null);

            cancelTask.run();

            assertTrue("verified Undertow session expiry must enter tracked dispatch (unarmed)",
                    trackedDuringExecute.get());
            assertFalse("verified Undertow session expiry must NOT latch asyncExecutors=false (unarmed)",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());

            // 3. Adversarial: passing the REAL SessionImpl$2$1 instance directly from app/test
            //    code (wrong caller frame) must FAIL CLOSED and latch asyncExecutors=false.
            RequestGate.open("xnio-expiry-2", null);
            RequestGate.await(1000);
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            trackedDuringExecute.set(false);
            capturedTask.set(null);

            execMethod.invoke(ownWorker, realWorkerTask);

            assertFalse("direct/reflective call with SessionImpl$2$1 must NOT enter tracked dispatch",
                    trackedDuringExecute.get());
            assertTrue("direct/reflective call with SessionImpl$2$1 must latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());

            // 4. Adversarial: passing an arbitrary app Runnable from outside a window must FAIL CLOSED.
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            trackedDuringExecute.set(false);
            execMethod.invoke(ownWorker, (Runnable) () -> { });
            assertFalse("app Runnable outside window must NOT enter tracked dispatch",
                    trackedDuringExecute.get());
            assertTrue("app Runnable outside window must latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());

            // 5. Predicate owner-identity checks: exact caller + exact owned worker + attached cancelTask.
            final String validCaller = "io.undertow.server.session.InMemorySessionManager$SessionImpl$2#run";
            assertTrue("exact caller + exact SessionImpl$2$1 + own worker must pass",
                    SinkAllowlist.isAllowedUndertowSessionExpiryXnioDispatch(ownWorker, realWorkerTask, validCaller));
            assertFalse("null receiver must fail closed",
                    SinkAllowlist.isAllowedUndertowSessionExpiryXnioDispatch(null, realWorkerTask, validCaller));
            assertFalse("foreign XnioWorker receiver must fail closed",
                    SinkAllowlist.isAllowedUndertowSessionExpiryXnioDispatch(foreignWorker, realWorkerTask, validCaller));
            assertFalse("non-SessionImpl$2$1 app Runnable must fail closed even with valid caller",
                    SinkAllowlist.isAllowedUndertowSessionExpiryXnioDispatch(ownWorker, () -> { }, validCaller));
            assertFalse("wrong caller frame must fail closed",
                    SinkAllowlist.isAllowedUndertowSessionExpiryXnioDispatch(ownWorker, realWorkerTask,
                            "com.example.App#run"));

            // Detached/forged cancelTask (session.cancelTask != task.this$1) must fail closed.
            java.lang.reflect.Constructor<?> cancelCtor = cancelTaskCls.getDeclaredConstructor(sessionImplCls);
            cancelCtor.setAccessible(true);
            Object detachedCancelTask = cancelCtor.newInstance(session);
            Runnable detachedWorkerTask = (Runnable) workerTaskCtor.newInstance(detachedCancelTask);
            assertFalse("detached SessionImpl$2 not registered as session.cancelTask must fail closed",
                    SinkAllowlist.isAllowedUndertowSessionExpiryXnioDispatch(ownWorker, detachedWorkerTask,
                            validCaller));

            // Forged Runnable in the same ClassLoader carrying a real this$1 == session.cancelTask
            // reference must STILL fail closed because its runtime class is not SessionImpl$2$1.
            Class<?> forgedTaskCls = cl.loadClass("org.example.ForgedExpiryTask");
            Runnable forgedTask = (Runnable) forgedTaskCls.getConstructor(Object.class).newInstance(cancelTask);
            assertFalse("forged Runnable with matching this$1 in same ClassLoader must fail closed",
                    SinkAllowlist.isAllowedUndertowSessionExpiryXnioDispatch(ownWorker, forgedTask, validCaller));
        } finally {
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(savedUnhooked);
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(savedLatch);
            RequestGate.disarm();
        }
    }

    @Test
    public void jettyAndUndertowLatchOnCallHooksFailClosedWhenInvoked() throws Exception {
        final ServerEntries transformer = new ServerEntries(true);
        String[][] targets = {
            {"org/eclipse/jetty/util/component/Graceful", "shutdown", "true", "true"},
            {"org/eclipse/jetty/util/VirtualThreads", "executeOnVirtualThread", "false", "true"},
            {"org/eclipse/jetty/util/thread/ThreadPool", "executeImmediately", "true", "true"},
            {"org/eclipse/jetty/util/thread/Invocable$InvocationType$1", "runWithoutBlocking", "false", "false"},
            {"io/undertow/websockets/jsr/ServerWebSocketContainer", "invokeEndpointMethod", "false", "false"},
            {"org/springframework/http/codec/multipart/DefaultPartHttpMessageReader", "read", "false", "false"},
        };

        boolean savedLatch = KeployDedupAgent.observedPreCapturedUntrackedExecutor.get();
        java.util.Set<String> savedUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
        try {
            for (String[] spec : targets) {
                String internalName = spec[0];
                String methodName = spec[1];
                boolean isInterface = Boolean.parseBoolean(spec[2]);
                boolean isStatic = Boolean.parseBoolean(spec[3]);
                String fqcn = internalName.replace('/', '.');

                byte[] raw = generateSyntheticLatchTarget(internalName, methodName, isInterface, isStatic);
                KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
                ServerEntries.setHookStatusForTests(false, false, false, false, false);

                byte[] out = transformer.transform(JdkSinkBridgeTest.class.getClassLoader(), internalName, null,
                        JdkSinkBridgeTest.class.getProtectionDomain(), raw);
                assertNotNull("LATCH_ON_CALL must instrument " + fqcn + "#" + methodName, out);
                assertFalse("loading " + fqcn + " must NOT latch asyncExecutors=false",
                        KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
                assertFalse("loading " + fqcn + " must NOT record unhooked async dispatcher",
                        ServerEntries.hasUnhookedAsyncDispatcher());

                ClassLoader loader = new ClassLoader(JdkSinkBridgeTest.class.getClassLoader()) {
                    @Override
                    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                        if (fqcn.equals(name)) {
                            Class<?> c = findLoadedClass(name);
                            if (c == null) {
                                c = defineClass(name, out, 0, out.length);
                            }
                            if (resolve) {
                                resolveClass(c);
                            }
                            return c;
                        }
                        return super.loadClass(name, resolve);
                    }
                };
                Class<?> cls = loader.loadClass(fqcn);
                RequestGate.open("latch-" + methodName, null);
                Object tok = RequestGate.enter();
                try {
                    Method m = cls.getDeclaredMethod(methodName);
                    Object inst = isStatic ? null : cls.getDeclaredConstructor().newInstance();
                    m.invoke(inst);
                } finally {
                    RequestGate.exit(tok);
                }
                assertTrue("invoking " + fqcn + "#" + methodName + " must latch asyncExecutors=false",
                        KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
                RequestGate.WindowOutcome outcome = RequestGate.awaitWindow(
                        TimeUnit.MILLISECONDS.toNanos(1000), true);
                assertTrue("invoking " + fqcn + "#" + methodName + " in-window must contaminate window: "
                        + outcome.contaminations, !outcome.contaminations.isEmpty());
            }
        } finally {
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(savedUnhooked);
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(savedLatch);
            RequestGate.disarm();
        }
    }

    private static byte[] generateSyntheticXnioWorker() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "org/xnio/XnioWorker", null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "trackedOut",
                "Ljava/util/concurrent/atomic/AtomicBoolean;", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "taskOut",
                "Ljava/util/concurrent/atomic/AtomicReference;", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "shouldThrow",
                "Ljava/util/concurrent/atomic/AtomicBoolean;", null, null).visitEnd();

        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>",
                "(Ljava/util/concurrent/atomic/AtomicBoolean;Ljava/util/concurrent/atomic/AtomicReference;"
                        + "Ljava/util/concurrent/atomic/AtomicBoolean;)V",
                null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitVarInsn(Opcodes.ALOAD, 1);
        init.visitFieldInsn(Opcodes.PUTFIELD, "org/xnio/XnioWorker", "trackedOut",
                "Ljava/util/concurrent/atomic/AtomicBoolean;");
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitVarInsn(Opcodes.ALOAD, 2);
        init.visitFieldInsn(Opcodes.PUTFIELD, "org/xnio/XnioWorker", "taskOut",
                "Ljava/util/concurrent/atomic/AtomicReference;");
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitVarInsn(Opcodes.ALOAD, 3);
        init.visitFieldInsn(Opcodes.PUTFIELD, "org/xnio/XnioWorker", "shouldThrow",
                "Ljava/util/concurrent/atomic/AtomicBoolean;");
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        MethodVisitor exec = cw.visitMethod(Opcodes.ACC_PUBLIC, "execute", "(Ljava/lang/Runnable;)V", null, null);
        exec.visitCode();
        exec.visitVarInsn(Opcodes.ALOAD, 0);
        exec.visitFieldInsn(Opcodes.GETFIELD, "org/xnio/XnioWorker", "trackedOut",
                "Ljava/util/concurrent/atomic/AtomicBoolean;");
        exec.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(JdkSinkBridgeTest.class),
                "isTrackedDispatchActiveForTest", "()Z", false);
        exec.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/concurrent/atomic/AtomicBoolean",
                "set", "(Z)V", false);
        exec.visitVarInsn(Opcodes.ALOAD, 0);
        exec.visitFieldInsn(Opcodes.GETFIELD, "org/xnio/XnioWorker", "taskOut",
                "Ljava/util/concurrent/atomic/AtomicReference;");
        exec.visitVarInsn(Opcodes.ALOAD, 1);
        exec.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/concurrent/atomic/AtomicReference",
                "set", "(Ljava/lang/Object;)V", false);
        org.objectweb.asm.Label noThrow = new org.objectweb.asm.Label();
        exec.visitVarInsn(Opcodes.ALOAD, 0);
        exec.visitFieldInsn(Opcodes.GETFIELD, "org/xnio/XnioWorker", "shouldThrow",
                "Ljava/util/concurrent/atomic/AtomicBoolean;");
        exec.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/concurrent/atomic/AtomicBoolean",
                "get", "()Z", false);
        exec.visitJumpInsn(Opcodes.IFEQ, noThrow);
        exec.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
        exec.visitInsn(Opcodes.DUP);
        exec.visitLdcInsn("rejected");
        exec.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>",
                "(Ljava/lang/String;)V", false);
        exec.visitInsn(Opcodes.ATHROW);
        exec.visitLabel(noThrow);
        exec.visitInsn(Opcodes.RETURN);
        exec.visitMaxs(0, 0);
        exec.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateSyntheticLatchTarget(String internalName, String methodName,
            boolean isInterface, boolean isStatic) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        int classAccess = isInterface ? (Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT)
                : Opcodes.ACC_PUBLIC;
        cw.visit(Opcodes.V1_8, classAccess, internalName, null, "java/lang/Object", null);
        if (!isInterface) {
            MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
            init.visitCode();
            init.visitVarInsn(Opcodes.ALOAD, 0);
            init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            init.visitInsn(Opcodes.RETURN);
            init.visitMaxs(0, 0);
            init.visitEnd();
        }
        int mAccess = Opcodes.ACC_PUBLIC | (isStatic ? Opcodes.ACC_STATIC : 0);
        MethodVisitor mv = cw.visitMethod(mAccess, methodName, "()V", null, null);
        mv.visitCode();
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    public void serverExecutorSinkHooksAllowInternalServerCallersAndFailClosedOnAppLibraryReflectionAndUnreadableLoader()
            throws Exception {
        final ServerEntries transformer = new ServerEntries(true);
        // {sinkInternal, methodName, desc, exactAllowedCallerInternal (or null if none), exactAllowedCallerMethod, unlistedServerCallerInternal, unlistedServerCallerMethod}
        String[][] specs = {
            {"org/eclipse/jetty/util/thread/QueuedThreadPool", "execute", "(Ljava/lang/Runnable;)V",
                "org/eclipse/jetty/util/thread/ReservedThreadExecutor", "startReservedThread",
                "org/eclipse/jetty/server/Server$ServerContext", "execute"},
            {"org/eclipse/jetty/util/thread/QueuedThreadPool", "tryExecute", "(Ljava/lang/Runnable;)Z",
                "org/eclipse/jetty/util/thread/ReservedThreadExecutor", "startReservedThread",
                "org/eclipse/jetty/server/handler/ContextHandler$ScopedContext", "execute"},
            {"org/eclipse/jetty/util/thread/MonitoredQueuedThreadPool", "execute", "(Ljava/lang/Runnable;)V",
                "org/eclipse/jetty/util/thread/ReservedThreadExecutor", "startReservedThread",
                "org/eclipse/jetty/util/VirtualThreads", "execute"},
            {"org/eclipse/jetty/util/thread/ExecutorThreadPool", "execute", "(Ljava/lang/Runnable;)V",
                "org/eclipse/jetty/util/thread/ReservedThreadExecutor", "startReservedThread",
                "org/eclipse/jetty/server/Server$ServerContext", "execute"},
            {"org/eclipse/jetty/util/thread/ExecutorThreadPool", "tryExecute", "(Ljava/lang/Runnable;)Z",
                "org/eclipse/jetty/util/thread/ReservedThreadExecutor", "startReservedThread",
                "org/eclipse/jetty/util/VirtualThreads", "execute"},
            {"org/eclipse/jetty/util/thread/ReservedThreadExecutor", "execute", "(Ljava/lang/Runnable;)V",
                "org/eclipse/jetty/annotations/AnnotationConfiguration", "scanForAnnotations",
                "org/eclipse/jetty/server/Server$ServerContext", "execute"},
            {"org/eclipse/jetty/util/thread/ReservedThreadExecutor", "tryExecute", "(Ljava/lang/Runnable;)Z",
                "org/eclipse/jetty/util/thread/QueuedThreadPool", "tryExecute",
                "org/eclipse/jetty/util/VirtualThreads", "execute"},
            {"org/eclipse/jetty/util/thread/TryExecutor$NoTryExecutor", "execute", "(Ljava/lang/Runnable;)V",
                "org/eclipse/jetty/util/thread/ReservedThreadExecutor", "startReservedThread",
                "org/eclipse/jetty/server/Server$ServerContext", "execute"},
            {"org/eclipse/jetty/util/thread/ScheduledExecutorScheduler", "schedule",
                "(Ljava/lang/Runnable;JLjava/util/concurrent/TimeUnit;)Ljava/lang/Object;",
                "org/eclipse/jetty/server/session/HouseKeeper", "startScavenging",
                "org/eclipse/jetty/util/thread/Scheduler", "schedule"},
            {"org/eclipse/jetty/util/thread/TimerScheduler", "schedule",
                "(Ljava/lang/Runnable;JLjava/util/concurrent/TimeUnit;)Ljava/lang/Object;",
                "org/eclipse/jetty/server/session/HouseKeeper", "startScavenging",
                "org/eclipse/jetty/util/thread/Scheduler", "schedule"},
            {"io/undertow/util/PipeliningExecutor", "execute", "(Ljava/lang/Runnable;)V",
                null, null,
                "io/undertow/server/HttpServerExchange", "dispatch"},
            {"org/xnio/nio/WorkerThread", "execute", "(Ljava/lang/Runnable;)V",
                "io/undertow/server/protocol/http/HttpReadListener", "exchangeComplete",
                "io/undertow/server/HttpServerExchange", "dispatch"},
            {"org/xnio/nio/WorkerThread", "executeAfter",
                "(Ljava/lang/Runnable;JLjava/util/concurrent/TimeUnit;)Ljava/lang/Object;",
                "io/undertow/util/DateUtils", "getCurrentDateTime",
                "io/undertow/util/WorkerUtils", "executeAfter"},
            {"org/xnio/nio/WorkerThread", "executeAtInterval",
                "(Ljava/lang/Runnable;JLjava/util/concurrent/TimeUnit;)Ljava/lang/Object;",
                "org/xnio/nio/WorkerThread$RepeatKey", "run",
                "io/undertow/util/WorkerUtils", "executeAfter"},
        };

        boolean savedLatch = KeployDedupAgent.observedPreCapturedUntrackedExecutor.get();
        java.util.Set<String> savedUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
        try {
            for (String[] spec : specs) {
                String sinkInternal = spec[0];
                String methodName = spec[1];
                String desc = spec[2];
                String internalCallerName = spec[3];
                String internalCallerMethod = spec[4];
                String unlistedCallerName = spec[5];
                String unlistedCallerMethod = spec[6];
                String sinkFqcn = sinkInternal.replace('/', '.');
                String callerFqcn = internalCallerName != null ? internalCallerName.replace('/', '.') : null;
                String unlistedFqcn = unlistedCallerName.replace('/', '.');

                byte[] rawSink = generateSyntheticServerExecutorSink(sinkInternal, methodName, desc);
                byte[] rawCaller = internalCallerName != null
                        ? generateSyntheticServerCaller(internalCallerName, internalCallerMethod, sinkInternal, methodName, desc)
                        : null;
                byte[] rawUnlisted = generateSyntheticServerCaller(unlistedCallerName, unlistedCallerMethod,
                        sinkInternal, methodName, desc);

                KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
                ServerEntries.setHookStatusForTests(false, false, false, false, false);
                byte[] transformed = transformer.transform(JdkSinkBridgeTest.class.getClassLoader(), sinkInternal,
                        null, JdkSinkBridgeTest.class.getProtectionDomain(), rawSink);
                assertNotNull("server executor sink must instrument " + sinkFqcn + "#" + methodName, transformed);
                assertFalse("transforming " + sinkFqcn + " must not fail", ServerEntries.hadAsyncHookFailure());

                // Retransform (changedAgain) must be idempotent and never double-hook or fail.
                byte[] retransformed = transformer.transform(JdkSinkBridgeTest.class.getClassLoader(), sinkInternal,
                        Object.class, JdkSinkBridgeTest.class.getProtectionDomain(), transformed);
                assertNotNull("retransforming " + sinkFqcn + " must return bytes", retransformed);
                assertFalse("retransforming " + sinkFqcn + " must not fail", ServerEntries.hadAsyncHookFailure());

                ClassLoader cl = new ClassLoader(JdkSinkBridgeTest.class.getClassLoader()) {
                    @Override
                    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                        byte[] bytes = null;
                        if (sinkFqcn.equals(name)) {
                            bytes = transformed;
                        } else if (callerFqcn != null && callerFqcn.equals(name)) {
                            bytes = rawCaller;
                        } else if (unlistedFqcn.equals(name)) {
                            bytes = rawUnlisted;
                        }
                        if (bytes != null) {
                            Class<?> c = findLoadedClass(name);
                            if (c == null) {
                                c = defineClass(name, bytes, 0, bytes.length);
                            }
                            if (resolve) {
                                resolveClass(c);
                            }
                            return c;
                        }
                        return super.loadClass(name, resolve);
                    }
                };
                Class<?> sinkCls = cl.loadClass(sinkFqcn);
                Object sinkInst = sinkCls.getDeclaredConstructor().newInstance();

                // 1. Exact cited internal caller (class#method) inside open window passes cleanly.
                if (callerFqcn != null) {
                    Class<?> internalCallerCls = cl.loadClass(callerFqcn);
                    RequestGate.disarm();
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
                    RequestGate.open("srv-ok-" + methodName, null);
                    Object tok = RequestGate.enter();
                    try {
                        internalCallerCls.getMethod(internalCallerMethod, Object.class, Runnable.class)
                                .invoke(null, sinkInst, (Runnable) () -> { });
                    } finally {
                        RequestGate.exit(tok);
                    }
                    RequestGate.WindowOutcome okOutcome = RequestGate.awaitWindow(TimeUnit.MILLISECONDS.toNanos(1000), true);
                    assertTrue("internal caller " + callerFqcn + "#" + internalCallerMethod + " -> " + sinkFqcn + "#" + methodName
                            + " must not contaminate: " + okOutcome.contaminations,
                            okOutcome.contaminations.isEmpty());
                    assertFalse("internal caller must not latch asyncExecutors=false",
                            KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());

                    // 1b. Same class with a different (unlisted) method MUST fail closed.
                    RequestGate.disarm();
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
                    RequestGate.open("srv-wrongm-" + methodName, null);
                    Object tokWm = RequestGate.enter();
                    try {
                        internalCallerCls.getMethod("unlistedMethod", Object.class, Runnable.class)
                                .invoke(null, sinkInst, (Runnable) () -> { });
                    } finally {
                        RequestGate.exit(tokWm);
                    }
                    RequestGate.WindowOutcome wmOutcome = RequestGate.awaitWindow(TimeUnit.MILLISECONDS.toNanos(1000), true);
                    assertTrue("unlisted method on " + callerFqcn + " -> " + sinkFqcn + "#" + methodName
                            + " must fail closed: " + wmOutcome.contaminations,
                            wmOutcome.contaminations.toString().contains("untracked-sink:server-executor:" + sinkFqcn + ":"));
                    assertTrue("unlisted method must latch asyncExecutors=false",
                            KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
                }

                // 1c. Unlisted same-package server forwarder MUST fail closed (no package-prefix trust).
                Class<?> unlistedCallerCls = cl.loadClass(unlistedFqcn);
                RequestGate.disarm();
                KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
                RequestGate.open("srv-fwd-" + methodName, null);
                Object tokFwd = RequestGate.enter();
                try {
                    unlistedCallerCls.getMethod(unlistedCallerMethod, Object.class, Runnable.class)
                            .invoke(null, sinkInst, (Runnable) () -> { });
                } finally {
                    RequestGate.exit(tokFwd);
                }
                RequestGate.WindowOutcome fwdOutcome = RequestGate.awaitWindow(TimeUnit.MILLISECONDS.toNanos(1000), true);
                assertTrue("unlisted server forwarder " + unlistedFqcn + "#" + unlistedCallerMethod
                        + " -> " + sinkFqcn + "#" + methodName + " must fail closed: " + fwdOutcome.contaminations,
                        fwdOutcome.contaminations.toString().contains("untracked-sink:server-executor:" + sinkFqcn + ":"));
                assertTrue("unlisted server forwarder must latch asyncExecutors=false",
                        KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());

                // 2. Reflective / external caller inside open window contaminates AND latches asyncExecutors=false.
                RequestGate.disarm();
                KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
                RequestGate.open("srv-ext-" + methodName, null);
                Object tok2 = RequestGate.enter();
                try {
                    if (desc.startsWith("(Ljava/lang/Runnable;)")) {
                        sinkCls.getMethod(methodName, Runnable.class).invoke(sinkInst, (Runnable) () -> { });
                    } else {
                        sinkCls.getMethod(methodName, Runnable.class, long.class, TimeUnit.class)
                                .invoke(sinkInst, (Runnable) () -> { }, Long.valueOf(10L), TimeUnit.MILLISECONDS);
                    }
                } finally {
                    RequestGate.exit(tok2);
                }
                RequestGate.WindowOutcome extOutcome = RequestGate.awaitWindow(TimeUnit.MILLISECONDS.toNanos(1000), true);
                assertTrue("external/reflective call to " + sinkFqcn + "#" + methodName
                        + " must contaminate with untracked-sink:server-executor: " + extOutcome.contaminations,
                        extOutcome.contaminations.toString().contains("untracked-sink:server-executor:" + sinkFqcn + ":"));
                assertTrue("external/reflective call to " + sinkFqcn + "#" + methodName
                        + " must latch asyncExecutors=false",
                        KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());

                // 3. External call outside any window latches asyncExecutors=false.
                RequestGate.disarm();
                KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
                if (desc.startsWith("(Ljava/lang/Runnable;)")) {
                    sinkCls.getMethod(methodName, Runnable.class).invoke(sinkInst, (Runnable) () -> { });
                } else {
                    sinkCls.getMethod(methodName, Runnable.class, long.class, TimeUnit.class)
                            .invoke(sinkInst, (Runnable) () -> { }, Long.valueOf(10L), TimeUnit.MILLISECONDS);
                }
                assertTrue("outside-window call to " + sinkFqcn + "#" + methodName + " must latch asyncExecutors=false",
                        KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());

                // 4. Unreadable loader fails closed (sets hadAsyncHookFailure()).
                ServerEntries.setHookStatusForTests(false, false, false, false, false);
                ClassLoader isolated = new ClassLoader(null) { };
                assertNull("isolated loader cannot access RequestGate for " + sinkFqcn,
                        transformer.transform(isolated, sinkInternal, null, null, rawSink));
                assertTrue("inaccessible loader for " + sinkFqcn + " must set hadAsyncHookFailure()",
                        ServerEntries.hadAsyncHookFailure());
            }
        } finally {
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(savedUnhooked);
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(savedLatch);
            RequestGate.disarm();
        }
    }

    @Test
    public void jettyAbstractTimeoutSinksRejectAppSubclassesAndUnlistedCallers() throws Exception {
        final ServerEntries transformer = new ServerEntries(true);
        boolean savedLatch = KeployDedupAgent.observedPreCapturedUntrackedExecutor.get();
        java.util.Set<String> savedUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
        try {
            // Verify all three public abstract Jetty timeout sinks (CyclicTimeout, CyclicTimeouts, IdleTimeout)
            // instrument cleanly, retransform idempotently, fail closed on unreadable loaders,
            // reject app subclasses, and allow only cited Jetty internal subclasses/callers.
            String[][] timerSpecs = {
                {"org/eclipse/jetty/io/CyclicTimeout", "schedule", "(JLjava/util/concurrent/TimeUnit;)Z",
                    "org/eclipse/jetty/session/SessionInactivityTimer$1", "org/example/AppCyclicTimeout"},
                {"org/eclipse/jetty/io/CyclicTimeouts", "schedule", "(Lorg/eclipse/jetty/io/CyclicTimeouts$Expirable;)V",
                    "org/eclipse/jetty/server/handler/QoSHandler$Timeouts", "org/example/AppCyclicTimeouts"},
                {"org/eclipse/jetty/io/IdleTimeout", "scheduleIdleTimeout", "(J)V",
                    "org/eclipse/jetty/io/SocketChannelEndPoint", "org/example/AppIdleTimeout"},
            };
            for (String[] ts : timerSpecs) {
                final String baseInternal = ts[0];
                final String methodName = ts[1];
                final String desc = ts[2];
                final String allowedSubInternal = ts[3];
                final String appSubInternal = ts[4];
                final String baseFqcn = baseInternal.replace('/', '.');
                final String allowedSubFqcn = allowedSubInternal.replace('/', '.');
                final String appSubFqcn = appSubInternal.replace('/', '.');

                final byte[] rawBase = generateSyntheticNoTaskSink(baseInternal, methodName, desc);
                ServerEntries.setHookStatusForTests(false, false, false, false, false);
                final byte[] hooked = transformer.transform(JdkSinkBridgeTest.class.getClassLoader(), baseInternal,
                        null, JdkSinkBridgeTest.class.getProtectionDomain(), rawBase);
                assertNotNull("timer sink must instrument " + baseFqcn + "#" + methodName, hooked);
                assertFalse("transforming " + baseFqcn + " must not fail", ServerEntries.hadAsyncHookFailure());

                byte[] rehooked = transformer.transform(JdkSinkBridgeTest.class.getClassLoader(), baseInternal,
                        Object.class, JdkSinkBridgeTest.class.getProtectionDomain(), hooked);
                assertNotNull("retransforming " + baseFqcn + " must succeed", rehooked);
                assertFalse("retransforming " + baseFqcn + " must not fail", ServerEntries.hadAsyncHookFailure());

                ClassLoader isolated = new ClassLoader(null) { };
                assertNull("isolated loader must fail closed for " + baseFqcn,
                        transformer.transform(isolated, baseInternal, null, null, rawBase));
                assertTrue("inaccessible loader must set hadAsyncHookFailure() for " + baseFqcn,
                        ServerEntries.hadAsyncHookFailure());

                // Runtime invocation of hooked synthetic base through an app subclass MUST latch
                // asyncExecutors=false, and so must the exact Jetty EndPoint class when no ServerConnector owns it.
                final byte[] appSubBytes = generateSyntheticSubclass(appSubInternal, baseInternal);
                final byte[] allowedSubBytes = generateSyntheticSubclass(allowedSubInternal, baseInternal);
                ClassLoader runtimeLoader = new ClassLoader(JdkSinkBridgeTest.class.getClassLoader()) {
                    @Override
                    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                        if (baseFqcn.equals(name)) {
                            Class<?> c = findLoadedClass(name);
                            if (c == null) {
                                c = defineClass(name, hooked, 0, hooked.length);
                            }
                            if (resolve) {
                                resolveClass(c);
                            }
                            return c;
                        }
                        if (appSubFqcn.equals(name)) {
                            Class<?> c = findLoadedClass(name);
                            if (c == null) {
                                c = defineClass(name, appSubBytes, 0, appSubBytes.length);
                            }
                            if (resolve) {
                                resolveClass(c);
                            }
                            return c;
                        }
                        if (allowedSubFqcn.equals(name)) {
                            Class<?> c = findLoadedClass(name);
                            if (c == null) {
                                c = defineClass(name, allowedSubBytes, 0, allowedSubBytes.length);
                            }
                            if (resolve) {
                                resolveClass(c);
                            }
                            return c;
                        }
                        return super.loadClass(name, resolve);
                    }
                };
                Class<?> baseCls = Class.forName(baseFqcn, true, runtimeLoader);
                Class<?> appSubCls = Class.forName(appSubFqcn, true, runtimeLoader);
                Class<?> allowedSubCls = Class.forName(allowedSubFqcn, true, runtimeLoader);
                Object appInst = appSubCls.getDeclaredConstructor().newInstance();
                Object allowedInst = allowedSubCls.getDeclaredConstructor().newInstance();

                // App subclass invoking hooked timer method outside window MUST latch asyncExecutors=false.
                KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
                RequestGate.disarm();
                invokeSyntheticTimerMethod(baseCls, appInst, methodName, desc);
                assertTrue("app subclass " + appSubFqcn + " calling hooked " + baseFqcn + "#" + methodName
                        + " must latch asyncExecutors=false",
                        KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());

                // For IdleTimeout, the exact Jetty EndPoint class alone is not enough: app code can
                // construct a SocketChannelEndPoint itself, so one that no ServerConnector's
                // ManagedSelector owns (this synthetic one has no _selector/_key/_channel) must latch;
                // for CyclicTimeout / CyclicTimeouts, even the internal subclass must fail closed
                // when invoked from an unlisted caller (this test method).
                KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
                invokeSyntheticTimerMethod(baseCls, allowedInst, methodName, desc);
                if ("org.eclipse.jetty.io.IdleTimeout".equals(baseFqcn)) {
                    assertTrue("exact Jetty EndPoint class " + allowedSubFqcn
                            + " not owned by a ServerConnector ManagedSelector must latch on IdleTimeout",
                            KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
                } else {
                    assertTrue("unlisted caller invoking " + allowedSubFqcn + " on " + baseFqcn
                            + " must still fail closed",
                            KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
                }
            }

            // Direct unit checks on SinkAllowlist.isAllowedServerExecutorCaller:
            // Public forwarders and public callback-bearing helpers MUST fail closed even though
            // they live in org.eclipse.jetty / io.undertow / org.xnio.
            assertFalse("VirtualThreads#execute must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.util.VirtualThreads#execute", new Object()));
            assertFalse("Server$ServerContext#execute must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.server.Server$ServerContext#execute", new Object()));
            assertFalse("ContextHandler$ScopedContext#execute must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.server.handler.ContextHandler$ScopedContext#execute", new Object()));
            assertFalse("SerializedInvoker$Link#run must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.util.thread.SerializedInvoker$Link#run", new Object()));
            assertFalse("EatWhatYouKill#dispatch must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.util.thread.strategy.EatWhatYouKill#dispatch", new Object()));
            assertFalse("AdaptiveExecutionStrategy#dispatch must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.util.thread.strategy.AdaptiveExecutionStrategy#dispatch", new Object()));
            assertFalse("HttpChannel#execute must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.server.HttpChannel#execute", new Object()));
            assertFalse("SelectorManager#execute must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.io.SelectorManager#execute", new Object()));
            assertFalse("LocalEndPoint#execute must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.server.LocalConnector$LocalEndPoint#execute", new Object()));
            assertFalse("AbstractConnection#failedCallback must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.io.AbstractConnection#failedCallback", new Object()));
            assertFalse("AbstractConnector#doStart with arbitrary task must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.server.AbstractConnector#doStart", new Object(), new Object()));
            assertFalse("QueuedThreadPool$Runner#run with arbitrary app task must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.util.thread.QueuedThreadPool$Runner#run", new Object(),
                            (Runnable) () -> { }));
            assertFalse("ManagedSelector#execute with arbitrary app task must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.io.ManagedSelector#execute", new Object(),
                            (Runnable) () -> { }));
            assertFalse("ManagedSelector#doStart with arbitrary app task must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.io.ManagedSelector#doStart", new Object(),
                            (Runnable) () -> { }));
            assertFalse("HttpConnection#onOpen with arbitrary/subclassed task must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.server.HttpConnection#onOpen", new Object(),
                            (Runnable) () -> { }));
            assertFalse("AsyncContextState#start must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.server.AsyncContextState#start", new Object(),
                            (Runnable) () -> { }));
            assertFalse("WorkerThread#run with arbitrary task must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.xnio.nio.WorkerThread",
                            "org.xnio.nio.WorkerThread#run", new Object(),
                            (Runnable) () -> { }));
            assertFalse("Scheduler#schedule default method must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.ScheduledExecutorScheduler",
                            "org.eclipse.jetty.util.thread.Scheduler#schedule", new Object()));
            assertFalse("Sweeper#activate must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.ScheduledExecutorScheduler",
                            "org.eclipse.jetty.util.thread.Sweeper#activate", new Object()));
            assertFalse("LowResourceMonitor#doStart must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.ScheduledExecutorScheduler",
                            "org.eclipse.jetty.server.LowResourceMonitor#doStart", new Object()));
            assertFalse("WorkerUtils#executeAfter must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.xnio.nio.WorkerThread",
                            "io.undertow.util.WorkerUtils#executeAfter", new Object()));
            assertFalse("ParseTimeoutUpdater#handleSchedule must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.xnio.nio.WorkerThread",
                            "io.undertow.server.protocol.ParseTimeoutUpdater#handleSchedule", new Object()));
            assertFalse("ConnectionUtils#doDrain must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.xnio.nio.WorkerThread",
                            "io.undertow.util.ConnectionUtils#doDrain", new Object()));
            assertFalse("Channels#resumeReadsAsync must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.xnio.nio.WorkerThread",
                            "org.xnio.channels.Channels#resumeReadsAsync", new Object()));
            assertFalse("EmptyStreamSourceChannel#resumeReads must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.xnio.nio.WorkerThread",
                            "org.xnio.channels.EmptyStreamSourceChannel#resumeReads", new Object()));
            assertFalse("EmptyStreamSourceConduit#resumeReads must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.xnio.nio.WorkerThread",
                            "org.xnio.conduits.EmptyStreamSourceConduit#resumeReads", new Object()));
            assertFalse("IdleTimeoutConduit#handleResumeTimeout must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.xnio.nio.WorkerThread",
                            "io.undertow.conduits.IdleTimeoutConduit#handleResumeTimeout", new Object()));
            assertFalse("ReadDispatchChannel#invokeListener must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.xnio.nio.WorkerThread",
                            "io.undertow.server.HttpServerExchange$ReadDispatchChannel#invokeListener", new Object()));
            assertFalse("SslConduit#runTasks must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.xnio.nio.WorkerThread",
                            "io.undertow.protocols.ssl.SslConduit#runTasks", new Object()));
            assertFalse("HttpServerExchange#dispatch must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.xnio.nio.WorkerThread",
                            "io.undertow.server.HttpServerExchange#dispatch", new Object()));
            assertFalse("ChannelListeners#invokeChannelListener must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.xnio.nio.WorkerThread",
                            "org.xnio.ChannelListeners#invokeChannelListener", new Object()));
            assertFalse("app subclass of CyclicTimeout must fail closed even from allowed caller",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.io.CyclicTimeout",
                            "org.eclipse.jetty.io.CyclicTimeouts#schedule", new Object()));
            assertFalse("app subclass of CyclicTimeouts must fail closed even from allowed caller",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.io.CyclicTimeouts",
                            "org.eclipse.jetty.server.handler.QoSHandler#suspend", new Object()));
            assertFalse("app subclass of IdleTimeout must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.io.IdleTimeout",
                            "org.eclipse.jetty.io.AbstractEndPoint#onOpen", new Object()));
            assertFalse("ByteArrayEndPoint on IdleTimeout must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.io.IdleTimeout",
                            "org.eclipse.jetty.io.AbstractEndPoint#onOpen",
                            new org.eclipse.jetty.io.ByteArrayEndPoint()));
            // SocketChannelEndPoint has a public constructor too: one that app code builds around its
            // own channel, with no ServerConnector ManagedSelector and no SelectionKey, must fail closed,
            // and so must the SSL endpoint of an SslConnection that wraps it.
            try (java.nio.channels.SocketChannel appChannel = java.nio.channels.SocketChannel.open()) {
                org.eclipse.jetty.io.SocketChannelEndPoint appEndPoint =
                        new org.eclipse.jetty.io.SocketChannelEndPoint(appChannel, null, null, null);
                assertFalse("app-built SocketChannelEndPoint on IdleTimeout must fail closed",
                        SinkAllowlist.isAllowedServerExecutorCaller(
                                "org.eclipse.jetty.io.IdleTimeout",
                                "org.eclipse.jetty.io.AbstractEndPoint#onOpen", appEndPoint));
                org.eclipse.jetty.io.ssl.SslConnection appSsl = new org.eclipse.jetty.io.ssl.SslConnection(
                        new org.eclipse.jetty.io.ArrayByteBufferPool(), Runnable::run, appEndPoint,
                        javax.net.ssl.SSLContext.getDefault().createSSLEngine());
                assertFalse("SSL endpoint over an app-built SocketChannelEndPoint on IdleTimeout must fail closed",
                        SinkAllowlist.isAllowedServerExecutorCaller(
                                "org.eclipse.jetty.io.IdleTimeout",
                                "org.eclipse.jetty.io.AbstractEndPoint#onOpen", appSsl.getDecryptedEndPoint()));
            }

            // Even if app code grabs a started ServerConnector's REAL ManagedSelector (reachable via
            // public ContainerLifeCycle.getBeans) and passes it to new SocketChannelEndPoint(...) with
            // either a null key or a SelectionKey registered on a foreign NIO Selector, IdleTimeout
            // MUST fail closed because selectionKey.channel()/_selector ownership does not match.
            org.eclipse.jetty.server.Server realServer = new org.eclipse.jetty.server.Server(0);
            try {
                realServer.start();
                org.eclipse.jetty.server.ServerConnector realConnector =
                        (org.eclipse.jetty.server.ServerConnector) realServer.getConnectors()[0];
                java.util.Collection<org.eclipse.jetty.io.ManagedSelector> realSelectors =
                        realConnector.getSelectorManager().getBeans(org.eclipse.jetty.io.ManagedSelector.class);
                assertFalse("started ServerConnector must expose at least one ManagedSelector", realSelectors.isEmpty());
                org.eclipse.jetty.io.ManagedSelector realManagedSelector = realSelectors.iterator().next();
                try (java.nio.channels.SocketChannel appChannel = java.nio.channels.SocketChannel.open();
                        java.nio.channels.Selector foreignSelector = java.nio.channels.Selector.open()) {
                    appChannel.configureBlocking(false);
                    java.nio.channels.SelectionKey foreignKey =
                            appChannel.register(foreignSelector, java.nio.channels.SelectionKey.OP_CONNECT);
                    org.eclipse.jetty.io.SocketChannelEndPoint epNullKey =
                            new org.eclipse.jetty.io.SocketChannelEndPoint(
                                    appChannel, realManagedSelector, null, realConnector.getScheduler());
                    assertFalse("app-built SocketChannelEndPoint with real ManagedSelector and null key must fail closed",
                            SinkAllowlist.isAllowedServerExecutorCaller(
                                    "org.eclipse.jetty.io.IdleTimeout",
                                    "org.eclipse.jetty.io.AbstractEndPoint#onOpen", epNullKey));
                    org.eclipse.jetty.io.SocketChannelEndPoint epForeignKey =
                            new org.eclipse.jetty.io.SocketChannelEndPoint(
                                    appChannel, realManagedSelector, foreignKey, realConnector.getScheduler());
                    assertFalse("app-built SocketChannelEndPoint with real ManagedSelector and foreign SelectionKey must fail closed",
                            SinkAllowlist.isAllowedServerExecutorCaller(
                                    "org.eclipse.jetty.io.IdleTimeout",
                                    "org.eclipse.jetty.io.AbstractEndPoint#onOpen", epForeignKey));
                }
            } finally {
                realServer.stop();
            }

            // Subclassed ServerConnector must fail closed on BOTH AbstractConnector#doStart (Acceptor)
            // and ManagedSelector/EatWhatYouKill owner walks (even though connector != null).
            org.eclipse.jetty.server.Server dummyServer = new org.eclipse.jetty.server.Server();
            org.eclipse.jetty.server.ServerConnector subConnector = new org.eclipse.jetty.server.ServerConnector(dummyServer) { };
            java.lang.reflect.Constructor<?> acceptorCtor = Class.forName("org.eclipse.jetty.server.AbstractConnector$Acceptor")
                    .getDeclaredConstructor(org.eclipse.jetty.server.AbstractConnector.class, int.class);
            acceptorCtor.setAccessible(true);
            Object subAcceptor = acceptorCtor.newInstance(subConnector, Integer.valueOf(0));
            assertFalse("Acceptor owned by subclassed ServerConnector must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.server.AbstractConnector#doStart", new Object(), subAcceptor));
            org.eclipse.jetty.io.SelectorManager subManager = subConnector.getSelectorManager();
            org.eclipse.jetty.io.ManagedSelector subManagedSelector = new org.eclipse.jetty.io.ManagedSelector(subManager, 0);
            java.lang.reflect.Field strategyField = org.eclipse.jetty.io.ManagedSelector.class.getDeclaredField("_strategy");
            strategyField.setAccessible(true);
            Object subStrategy = strategyField.get(subManagedSelector);
            assertFalse("ExecutionStrategy owned by subclassed ServerConnector must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.util.thread.QueuedThreadPool$Runner#run", new Object(), subStrategy));

            // App-built EatWhatYouKill (non-ManagedSelector producer) must fail closed even from QTP Runner#run.
            org.eclipse.jetty.util.thread.strategy.EatWhatYouKill appEwyk =
                    new org.eclipse.jetty.util.thread.strategy.EatWhatYouKill(() -> () -> { }, Runnable::run);
            assertFalse("app-built EatWhatYouKill on QueuedThreadPool$Runner#run must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.util.thread.QueuedThreadPool$Runner#run", new Object(), appEwyk));

            // Servlet scheduleDispatch callers MUST fail closed on arbitrary Runnables (only exact
            // HttpChannel/HttpChannelOverHttp or ScopedContext->ServletChannel lambdas pass).
            assertFalse("HttpChannelState#scheduleDispatch with arbitrary task must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.server.HttpChannelState#scheduleDispatch", new Object(),
                            (Runnable) () -> { }));
            assertFalse("ee10 ServletChannelState#scheduleDispatch with arbitrary task must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.ee10.servlet.ServletChannelState#scheduleDispatch", new Object(),
                            (Runnable) () -> { }));
            assertFalse("ee11 ServletChannelState#scheduleDispatch with arbitrary task must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.QueuedThreadPool",
                            "org.eclipse.jetty.ee11.servlet.ServletChannelState#scheduleDispatch", new Object(),
                            (Runnable) () -> { }));

            // TimerScheduler#run only permits re-arming itself (task == receiver, exact TimerScheduler).
            org.eclipse.jetty.util.thread.TimerScheduler tsInst = new org.eclipse.jetty.util.thread.TimerScheduler();
            assertTrue("TimerScheduler#run re-arming itself must pass",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.TimerScheduler",
                            "org.eclipse.jetty.util.thread.TimerScheduler#run", tsInst, tsInst));
            assertFalse("TimerScheduler#run with arbitrary task must fail closed",
                    SinkAllowlist.isAllowedServerExecutorCaller(
                            "org.eclipse.jetty.util.thread.TimerScheduler",
                            "org.eclipse.jetty.util.thread.TimerScheduler#run", tsInst, (Runnable) () -> { }));

            // Live transformed TimerScheduler: starting it and waiting past its once-a-second
            // self-re-arm (TimerScheduler#run -> schedule(this, 1, SECONDS)) MUST NOT latch
            // asyncExecutors=false (requires keeping TimerScheduler#run visible on stack walk).
            final ClassLoader parentCl = JdkSinkBridgeTest.class.getClassLoader();
            ClassLoader timerLoader = new ClassLoader(parentCl) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    if ("org.eclipse.jetty.util.thread.TimerScheduler".equals(name)
                            || name.startsWith("org.eclipse.jetty.util.thread.TimerScheduler$")) {
                        Class<?> loaded = findLoadedClass(name);
                        if (loaded == null) {
                            String internal = name.replace('.', '/');
                            try (java.io.InputStream in = parentCl.getResourceAsStream(internal + ".class")) {
                                assertNotNull("missing class bytes for " + name, in);
                                java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                                byte[] buf = new byte[4096];
                                int r;
                                while ((r = in.read(buf)) >= 0) {
                                    baos.write(buf, 0, r);
                                }
                                byte[] raw = baos.toByteArray();
                                byte[] transformed = transformer.transform(this, internal, null,
                                        JdkSinkBridgeTest.class.getProtectionDomain(), raw);
                                byte[] def = transformed != null ? transformed : raw;
                                loaded = defineClass(name, def, 0, def.length);
                            } catch (Exception e) {
                                throw new ClassNotFoundException(name, e);
                            }
                        }
                        if (resolve) {
                            resolveClass(loaded);
                        }
                        return loaded;
                    }
                    return super.loadClass(name, resolve);
                }
            };
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            RequestGate.disarm();
            Object liveTimer = timerLoader.loadClass("org.eclipse.jetty.util.thread.TimerScheduler")
                    .getDeclaredConstructor(String.class, boolean.class)
                    .newInstance("keploy-test-timer", Boolean.TRUE);
            try {
                liveTimer.getClass().getMethod("start").invoke(liveTimer);
                Thread.sleep(1350L);
                assertFalse("live TimerScheduler self-re-arm must keep asyncExecutors=true (must not latch)",
                        KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            } finally {
                liveTimer.getClass().getMethod("stop").invoke(liveTimer);
            }

            // Transparent delegate skip MUST be method-exact: a non-execute method on HttpChannel
            // or SelectorManager calling QueuedThreadPool#execute MUST NOT be skipped even when
            // invoked by an allowlisted caller (ReservedThreadExecutor#startReservedThread).
            final String qtpInternal = "org/eclipse/jetty/util/thread/QueuedThreadPool";
            final byte[] rawQtp = generateSyntheticServerExecutorSink(qtpInternal, "execute", "(Ljava/lang/Runnable;)V");
            final byte[] hookedQtp = transformer.transform(JdkSinkBridgeTest.class.getClassLoader(), qtpInternal,
                    null, JdkSinkBridgeTest.class.getProtectionDomain(), rawQtp);
            for (final String delegateInternal : new String[] {
                "org/eclipse/jetty/server/HttpChannel",
                "org/eclipse/jetty/io/SelectorManager"
            }) {
                final String delegateFqcn = delegateInternal.replace('/', '.');
                final byte[] rawDelegate = generateSyntheticServerCaller(delegateInternal,
                        "nonExecuteHelper", qtpInternal, "execute", "(Ljava/lang/Runnable;)V");
                final byte[] rawAllowedParent = generateSyntheticStaticRelay(
                        "org/eclipse/jetty/util/thread/ReservedThreadExecutor", "startReservedThread",
                        delegateInternal, "nonExecuteHelper");
                ClassLoader skipGuardLoader = new ClassLoader(JdkSinkBridgeTest.class.getClassLoader()) {
                    @Override
                    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                        byte[] bytes = null;
                        if ("org.eclipse.jetty.util.thread.QueuedThreadPool".equals(name)) {
                            bytes = hookedQtp;
                        } else if (delegateFqcn.equals(name)) {
                            bytes = rawDelegate;
                        } else if ("org.eclipse.jetty.util.thread.ReservedThreadExecutor".equals(name)) {
                            bytes = rawAllowedParent;
                        }
                        if (bytes != null) {
                            Class<?> c = findLoadedClass(name);
                            if (c == null) {
                                c = defineClass(name, bytes, 0, bytes.length);
                            }
                            if (resolve) {
                                resolveClass(c);
                            }
                            return c;
                        }
                        return super.loadClass(name, resolve);
                    }
                };
                Object qtpObj = skipGuardLoader.loadClass("org.eclipse.jetty.util.thread.QueuedThreadPool")
                        .getDeclaredConstructor().newInstance();
                KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
                RequestGate.disarm();
                skipGuardLoader.loadClass("org.eclipse.jetty.util.thread.ReservedThreadExecutor")
                        .getMethod("startReservedThread", Object.class, Runnable.class)
                        .invoke(null, qtpObj, (Runnable) () -> { });
                assertTrue("non-execute method on " + delegateFqcn
                        + " must NOT be skipped and must latch asyncExecutors=false",
                        KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            }
        } finally {
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(savedUnhooked);
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(savedLatch);
            RequestGate.disarm();
        }
    }

    @Test
    public void xnioWorkerOverrideVerificationRejectsSubclassesOverridingExecuteOrSubmit() throws Exception {
        final ServerEntries transformer = new ServerEntries(true);
        boolean savedLatch = KeployDedupAgent.observedPreCapturedUntrackedExecutor.get();
        java.util.Set<String> savedUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
        try {
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            byte[] baseBytes = generateSyntheticAbstractExecutorXnioWorker();
            byte[] goodSubBytes = generateSyntheticXnioSubclass("org/example/GoodSubWorker", false, false);
            byte[] badExecBytes = generateSyntheticXnioSubclass("org/example/BadExecSubWorker", true, false);
            byte[] badSubmitBytes = generateSyntheticXnioSubclass("org/example/BadSubmitSubWorker", false, true);

            ClassLoader holderLoader = new ClassLoader(JdkSinkBridgeTest.class.getClassLoader()) {
                private byte[] hookedBase;

                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    byte[] raw = null;
                    if ("org.xnio.XnioWorker".equals(name)) {
                        if (hookedBase == null) {
                            hookedBase = transformer.transform(this, "org/xnio/XnioWorker", null,
                                    JdkSinkBridgeTest.class.getProtectionDomain(), baseBytes);
                        }
                        raw = hookedBase;
                    } else if ("org.example.GoodSubWorker".equals(name)) {
                        raw = goodSubBytes;
                    } else if ("org.example.BadExecSubWorker".equals(name)) {
                        raw = badExecBytes;
                    } else if ("org.example.BadSubmitSubWorker".equals(name)) {
                        raw = badSubmitBytes;
                    }
                    if (raw != null) {
                        Class<?> c = findLoadedClass(name);
                        if (c == null) {
                            c = defineClass(name, raw, 0, raw.length);
                        }
                        if (resolve) {
                            resolveClass(c);
                        }
                        return c;
                    }
                    return super.loadClass(name, resolve);
                }
            };

            Object good = holderLoader.loadClass("org.example.GoodSubWorker").getDeclaredConstructor().newInstance();
            Object badExec = holderLoader.loadClass("org.example.BadExecSubWorker").getDeclaredConstructor().newInstance();
            Object badSubmit = holderLoader.loadClass("org.example.BadSubmitSubWorker").getDeclaredConstructor().newInstance();

            assertTrue("non-overriding hooked XnioWorker subclass must be accepted",
                    ServerEntries.isHookedXnioWorker(good));
            assertFalse("XnioWorker subclass overriding execute(Runnable) must be rejected",
                    ServerEntries.isHookedXnioWorker(badExec));
            assertFalse("XnioWorker subclass overriding submit(Runnable) must be rejected",
                    ServerEntries.isHookedXnioWorker(badSubmit));

            ServerEntries.setHookStatusForTests(false, false, false, false, true);
            assertFalse("asyncHookFailed=true must fail closed in isHookedXnioWorker",
                    ServerEntries.isHookedXnioWorker(good));
        } finally {
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(savedUnhooked);
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(savedLatch);
            RequestGate.disarm();
        }
    }

    @Test
    public void latchOnCallFailsClosedWhenClassReferencesOnlyUnhookedDispatcherTag7AndLacksTargetMethods() {
        final ServerEntries transformer = new ServerEntries(true);
        java.util.Set<String> savedUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
        try {
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            // Synthetic DefaultPartHttpMessageReader missing read/setBlockingOperationScheduler
            // whose constant pool contains ONLY a CONSTANT_Class (tag 7) reference to
            // reactor/core/scheduler/Schedulers (zero tag 10/11 DISPATCH_PRIMITIVE_METHODS refs).
            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
            cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC,
                    "org/springframework/http/codec/multipart/DefaultPartHttpMessageReader",
                    null, "java/lang/Object", null);
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "other", "()Ljava/lang/Class;", null, null);
            mv.visitCode();
            mv.visitLdcInsn(Type.getObjectType("reactor/core/scheduler/Schedulers"));
            mv.visitInsn(Opcodes.ARETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
            cw.visitEnd();

            byte[] out = transformer.transform(JdkSinkBridgeTest.class.getClassLoader(),
                    "org/springframework/http/codec/multipart/DefaultPartHttpMessageReader",
                    null, JdkSinkBridgeTest.class.getProtectionDomain(), cw.toByteArray());
            assertNull("missing latch methods must return null", out);
            assertTrue("missing latch methods with tag-7 UNHOOKED_ASYNC_DISPATCHERS ref must set hadAsyncHookFailure()",
                    ServerEntries.hadAsyncHookFailure());
        } finally {
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(savedUnhooked);
        }
    }

    @Test
    public void newlyAllowlistedJettyAndSpringBootDispatchClassesHaveVerifiedLoadAndSinkBehaviour() {
        final ServerEntries transformer = new ServerEntries(true);
        String[] jettyEntries = {
            "org/eclipse/jetty/io/ssl/SslConnection$SslEndPoint",
            "org/eclipse/jetty/io/ssl/SslConnection$SslEndPoint$IncompleteWriteCallback",
            "org/eclipse/jetty/server/ShutdownService",
            "org/eclipse/jetty/server/internal/HttpConnection",
            "org/eclipse/jetty/server/internal/HttpConnection$HttpStreamOverHTTP1",
            "org/eclipse/jetty/util/thread/SerializedInvoker$Link",
            "org/eclipse/jetty/util/thread/strategy/AdaptiveExecutionStrategy",
        };
        String[] springBootInfraEntries = {
            "org/springframework/boot/autoconfigure/BackgroundPreinitializer",
            "org/springframework/boot/jetty/GracefulShutdown",
            "org/springframework/boot/web/embedded/jetty/GracefulShutdown",
        };
        java.util.Set<String> savedUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
        try {
            for (String internal : jettyEntries) {
                String fqcn = internal.replace('/', '.');
                ServerEntries.setHookStatusForTests(false, false, false, false, false);
                byte[] synthetic = generateClassReferencingExecutorAndThreadStart(internal);
                transformer.transform(JdkSinkBridgeTest.class.getClassLoader(), internal, null,
                        JdkSinkBridgeTest.class.getProtectionDomain(), synthetic);
                assertFalse("load-time scan must exempt allowlisted Jetty internal class " + fqcn,
                        ServerEntries.hasUnhookedAsyncDispatcher());
                assertFalse("Jetty class " + fqcn + " must NOT be allowlisted in SinkAllowlist thread callers",
                        SinkAllowlist.isAllowlistedThreadStartCaller(fqcn));
                assertFalse("Jetty class " + fqcn + " must NOT be allowlisted in SinkAllowlist pool callers",
                        SinkAllowlist.isAllowlistedPoolCaller(fqcn));
                assertFalse("Jetty class " + fqcn + " must NOT be allowlisted in SinkAllowlist FJP",
                        SinkAllowlist.isAllowlistedFjpSubmit(null, null, fqcn, null));
                assertFalse("Jetty class " + fqcn + " must NOT be allowlisted in SinkAllowlist Timer",
                        SinkAllowlist.isAllowlistedTimerSched(null, null, fqcn, null));
            }
            for (String internal : springBootInfraEntries) {
                String fqcn = internal.replace('/', '.');
                ServerEntries.setHookStatusForTests(false, false, false, false, false);
                byte[] synthetic = generateClassReferencingExecutorAndThreadStart(internal);
                transformer.transform(JdkSinkBridgeTest.class.getClassLoader(), internal, null,
                        JdkSinkBridgeTest.class.getProtectionDomain(), synthetic);
                assertFalse("load-time scan must exempt verified Spring Boot infra class " + fqcn,
                        ServerEntries.hasUnhookedAsyncDispatcher());
                assertTrue("Spring Boot infra class " + fqcn + " must be allowlisted as INFRA_THREAD_CALLERS",
                        SinkAllowlist.isAllowlistedThreadStartCaller(fqcn));
                assertFalse("Spring Boot infra class " + fqcn + " must NOT be allowlisted as pool caller",
                        SinkAllowlist.isAllowlistedPoolCaller(fqcn));
                assertFalse("Spring Boot infra class " + fqcn + " must NOT be allowlisted in FJP",
                        SinkAllowlist.isAllowlistedFjpSubmit(null, null, fqcn, null));
                assertFalse("Spring Boot infra class " + fqcn + " must NOT be allowlisted in Timer",
                        SinkAllowlist.isAllowlistedTimerSched(null, null, fqcn, null));
            }
        } finally {
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(savedUnhooked);
        }
    }

    private static byte[] generateSyntheticServerExecutorSink(String internalName, String methodName, String desc) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, methodName, desc, null, null);
        mv.visitCode();
        if (desc.endsWith(")V")) {
            mv.visitInsn(Opcodes.RETURN);
        } else if (desc.endsWith(")Z")) {
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.IRETURN);
        } else {
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitInsn(Opcodes.ARETURN);
        }
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateSyntheticStaticRelay(String callerInternal, String callerMethodName,
            String targetInternal, String targetMethodName) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, callerInternal, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, callerMethodName,
                "(Ljava/lang/Object;Ljava/lang/Runnable;)V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, targetInternal, targetMethodName,
                "(Ljava/lang/Object;Ljava/lang/Runnable;)V", false);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateSyntheticServerCaller(String callerInternal, String callerMethodName,
            String sinkInternal, String methodName, String desc) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, callerInternal, null, "java/lang/Object", null);
        for (String cm : new String[] {callerMethodName, "unlistedMethod"}) {
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, cm,
                    "(Ljava/lang/Object;Ljava/lang/Runnable;)V", null, null);
            mv.visitCode();
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitTypeInsn(Opcodes.CHECKCAST, sinkInternal);
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            if (!desc.startsWith("(Ljava/lang/Runnable;)")) {
                mv.visitLdcInsn(Long.valueOf(10L));
                mv.visitFieldInsn(Opcodes.GETSTATIC, "java/util/concurrent/TimeUnit", "MILLISECONDS",
                        "Ljava/util/concurrent/TimeUnit;");
            }
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, sinkInternal, methodName, desc, false);
            if (!desc.endsWith(")V")) {
                mv.visitInsn(Opcodes.POP);
            }
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateSyntheticNoTaskSink(String internalName, String methodName, String desc) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, methodName, desc, null, null);
        mv.visitCode();
        if (desc.endsWith(")Z")) {
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.IRETURN);
        } else if (desc.endsWith(")V")) {
            mv.visitInsn(Opcodes.RETURN);
        } else {
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitInsn(Opcodes.ARETURN);
        }
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateSyntheticAbstractExecutorXnioWorker() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "org/xnio/XnioWorker", null,
                "java/util/concurrent/AbstractExecutorService", null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/concurrent/AbstractExecutorService", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        MethodVisitor exec = cw.visitMethod(Opcodes.ACC_PUBLIC, "execute", "(Ljava/lang/Runnable;)V", null, null);
        exec.visitCode();
        exec.visitInsn(Opcodes.RETURN);
        exec.visitMaxs(0, 0);
        exec.visitEnd();

        for (String name : new String[] {"shutdown", "isShutdown", "isTerminated"}) {
            MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC, name,
                    "shutdown".equals(name) ? "()V" : "()Z", null, null);
            m.visitCode();
            if ("shutdown".equals(name)) {
                m.visitInsn(Opcodes.RETURN);
            } else {
                m.visitInsn(Opcodes.ICONST_0);
                m.visitInsn(Opcodes.IRETURN);
            }
            m.visitMaxs(0, 0);
            m.visitEnd();
        }
        MethodVisitor sn = cw.visitMethod(Opcodes.ACC_PUBLIC, "shutdownNow", "()Ljava/util/List;", null, null);
        sn.visitCode();
        sn.visitInsn(Opcodes.ACONST_NULL);
        sn.visitInsn(Opcodes.ARETURN);
        sn.visitMaxs(0, 0);
        sn.visitEnd();

        MethodVisitor at = cw.visitMethod(Opcodes.ACC_PUBLIC, "awaitTermination",
                "(JLjava/util/concurrent/TimeUnit;)Z", null, null);
        at.visitCode();
        at.visitInsn(Opcodes.ICONST_1);
        at.visitInsn(Opcodes.IRETURN);
        at.visitMaxs(0, 0);
        at.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateSyntheticXnioSubclass(String internalName, boolean overrideExecute,
            boolean overrideSubmit) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "org/xnio/XnioWorker", null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/xnio/XnioWorker", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        if (overrideExecute) {
            MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC, "execute", "(Ljava/lang/Runnable;)V", null, null);
            m.visitCode();
            m.visitInsn(Opcodes.RETURN);
            m.visitMaxs(0, 0);
            m.visitEnd();
        }
        if (overrideSubmit) {
            MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC, "submit",
                    "(Ljava/lang/Runnable;)Ljava/util/concurrent/Future;", null, null);
            m.visitCode();
            m.visitInsn(Opcodes.ACONST_NULL);
            m.visitInsn(Opcodes.ARETURN);
            m.visitMaxs(0, 0);
            m.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateSyntheticSubclass(String subInternalName, String superInternalName) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, subInternalName, null, superInternalName, null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, superInternalName, "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static void invokeSyntheticTimerMethod(Class<?> baseCls, Object instance, String methodName, String desc)
            throws Exception {
        if ("(JLjava/util/concurrent/TimeUnit;)Z".equals(desc)) {
            baseCls.getMethod(methodName, long.class, TimeUnit.class)
                    .invoke(instance, Long.valueOf(10L), TimeUnit.MILLISECONDS);
        } else if ("(J)V".equals(desc)) {
            baseCls.getMethod(methodName, long.class).invoke(instance, Long.valueOf(10L));
        } else {
            // Single-arg reference method (e.g. CyclicTimeouts#schedule(Expirable)).
            for (java.lang.reflect.Method m : baseCls.getMethods()) {
                if (methodName.equals(m.getName()) && m.getParameterCount() == 1) {
                    m.invoke(instance, new Object[] { null });
                    return;
                }
            }
            throw new NoSuchMethodException(baseCls.getName() + "#" + methodName + desc);
        }
    }

    private static byte[] generateClassReferencingExecutorAndThreadStart(String internalName) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "ref",
                "(Ljava/util/concurrent/Executor;Ljava/lang/Thread;Ljava/lang/Runnable;)V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/concurrent/Executor", "execute",
                "(Ljava/lang/Runnable;)V", true);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Thread", "start", "()V", false);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    public void pgjdbcLazyCleanerSharedTimerAndPgConnectionFollowFailClosedAllowlist() throws Exception {
        ExecutorService plain = Executors.newSingleThreadExecutor();
        Thread plainThread = new Thread(() -> { });
        Runnable plainTask = () -> { };
        String[] callerOut = new String[1];
        boolean savedLatch = KeployDedupAgent.observedPreCapturedUntrackedExecutor.get();
        java.util.Set<String> savedUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
        try {
            // LazyCleaner, LazyCleanerImpl, and SharedTimer are allowed at thread-start, never at TPE/STPE/Timer.
            for (String cls : new String[] {
                "org.postgresql.util.LazyCleaner",
                "org.postgresql.util.LazyCleanerImpl",
                "org.postgresql.util.SharedTimer",
            }) {
                assertTrue(cls + " must be allowed at thread-start",
                        SinkAllowlist.isAllowlistedThreadStart(plainThread, cls, callerOut));
                assertFalse(cls + " must NOT be allowed at TPE",
                        SinkAllowlist.isAllowlistedTpeExecute(plain, plainTask, cls, callerOut));
                assertFalse(cls + " must NOT be allowed at Timer",
                        SinkAllowlist.isAllowlistedTimerSched(new Object(), plainTask, cls, callerOut));
            }
            // pgjdbc 42.7.15+ LazyCleanerImpl (JDK 8 root) uses ForkJoinPool.commonPool().execute;
            // only commonPool is allowed, never a custom ForkJoinPool or another caller.
            // Both fjp-submit AND ForkJoinWorkerThread thread-start (including worker creation
            // via ForkJoinPool$WorkQueue on JDK 11+ shaded/non-MRJAR apps) must follow the same
            // fail-closed boundary.
            ForkJoinPool customFjp = new ForkJoinPool(1);
            try {
                assertTrue("LazyCleanerImpl on ForkJoinPool.commonPool must be allowed",
                        SinkAllowlist.isAllowlistedFjpSubmit(ForkJoinPool.commonPool(), plainTask,
                                "org.postgresql.util.LazyCleanerImpl", callerOut));
                assertFalse("LazyCleanerImpl on custom ForkJoinPool must fail closed",
                        SinkAllowlist.isAllowlistedFjpSubmit(customFjp, plainTask,
                                "org.postgresql.util.LazyCleanerImpl", callerOut));
                assertFalse("LazyCleaner on ForkJoinPool.commonPool must fail closed",
                        SinkAllowlist.isAllowlistedFjpSubmit(ForkJoinPool.commonPool(), plainTask,
                                "org.postgresql.util.LazyCleaner", callerOut));

                java.util.concurrent.ForkJoinWorkerThread commonWorker =
                        ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(ForkJoinPool.commonPool());
                java.util.concurrent.ForkJoinWorkerThread customWorker =
                        ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(customFjp);
                assertTrue("LazyCleanerImpl ForkJoinWorkerThread on commonPool must be allowed",
                        SinkAllowlist.isAllowlistedThreadStart(commonWorker,
                                "org.postgresql.util.LazyCleanerImpl", callerOut));
                assertFalse("LazyCleaner ForkJoinWorkerThread on commonPool must fail closed",
                        SinkAllowlist.isAllowlistedThreadStart(commonWorker,
                                "org.postgresql.util.LazyCleaner", callerOut));
                assertFalse("arbitrary caller ForkJoinWorkerThread on commonPool must fail closed",
                        SinkAllowlist.isAllowlistedThreadStart(commonWorker,
                                "com.example.App", callerOut));
                assertFalse("LazyCleanerImpl ForkJoinWorkerThread on custom ForkJoinPool must fail closed",
                        SinkAllowlist.isAllowlistedThreadStart(customWorker,
                                "org.postgresql.util.LazyCleanerImpl", callerOut));
                assertTrue("ForkJoinPool$WorkQueue must be skipped as internal FJP frame",
                        SinkAllowlist.isSkippedCallerFrame("java.util.concurrent.ForkJoinPool$WorkQueue", false, null));
                assertFalse("unallowlisted caller must not be skipped",
                        SinkAllowlist.isSkippedCallerFrame("com.example.App", false, null));
            } finally {
                customFjp.shutdownNow();
            }

            // scanRemainingDispatchPrimitives must fail closed on corrupt bytecode (never swallow Throwable).
            boolean savedAsyncFailed = ServerEntries.hadAsyncHookFailure();
            java.util.Set<String> savedAsyncUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
            try {
                ServerEntries.setHookStatusForTests(false, false, false, false, false);
                ServerEntries.scanRemainingDispatchPrimitives("com/example/CorruptDispatch", new byte[32]);
                assertTrue("corrupt bytecode scan must set hadAsyncHookFailure",
                        ServerEntries.hadAsyncHookFailure());
                assertTrue("corrupt bytecode scan must record unhooked async dispatcher",
                        ServerEntries.hasUnhookedAsyncDispatcher());
            } finally {
                ServerEntries.setHookStatusForTests(false, false, false, false, savedAsyncFailed);
                ServerEntries.restoreUnhookedAsyncDispatchers(savedAsyncUnhooked);
            }

            // PgConnection Timer.schedule is allowed ONLY for pgjdbc's internal StatementCancelTimerTask.
            assertFalse("PgConnection with arbitrary TimerTask must fail closed",
                    SinkAllowlist.isAllowlistedTimerSched(new Object(), plainTask,
                            "org.postgresql.jdbc.PgConnection", callerOut));
            assertFalse("PgConnection must NOT be allowed at thread-start",
                    SinkAllowlist.isAllowlistedThreadStart(plainThread,
                            "org.postgresql.jdbc.PgConnection", callerOut));

            final byte[] cancelTaskBytes = generateSimpleClass("org/postgresql/jdbc/StatementCancelTimerTask");
            ClassLoader taskLoader = new ClassLoader(JdkSinkBridgeTest.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    if ("org.postgresql.jdbc.StatementCancelTimerTask".equals(name)) {
                        Class<?> c = findLoadedClass(name);
                        if (c == null) {
                            c = defineClass(name, cancelTaskBytes, 0, cancelTaskBytes.length);
                        }
                        if (resolve) {
                            resolveClass(c);
                        }
                        return c;
                    }
                    return super.loadClass(name, resolve);
                }
            };
            Class<?> cancelTaskClass = taskLoader.loadClass("org.postgresql.jdbc.StatementCancelTimerTask");
            Object cancelTask = cancelTaskClass.getDeclaredConstructor().newInstance();
            assertTrue("PgConnection with StatementCancelTimerTask must be allowed at Timer",
                    SinkAllowlist.isAllowlistedTimerSched(new Object(), cancelTask,
                            "org.postgresql.jdbc.PgConnection", callerOut));
            assertFalse("non-PgConnection caller with StatementCancelTimerTask must fail closed",
                    SinkAllowlist.isAllowlistedTimerSched(new Object(), cancelTask,
                            "com.example.AppService", callerOut));

            // Load-time audit: LazyCleaner stays clean; PgConnection stays clean on load and latches on abort().
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            ServerEntries.restoreUnhookedAsyncDispatchers(java.util.Collections.<String>emptySet());
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries entries = new ServerEntries(true);

            byte[] lazyBytes = generateClassReferencingExecutorAndThreadStart("org/postgresql/util/LazyCleaner");
            entries.transform(JdkSinkBridgeTest.class.getClassLoader(), "org/postgresql/util/LazyCleaner", null,
                    JdkSinkBridgeTest.class.getProtectionDomain(), lazyBytes);
            assertFalse("LazyCleaner load must NOT record unhooked async dispatcher",
                    ServerEntries.hasUnhookedAsyncDispatcher());

            byte[] lazyImplBytes = generateClassReferencingExecutorAndThreadStart("org/postgresql/util/LazyCleanerImpl");
            entries.transform(JdkSinkBridgeTest.class.getClassLoader(), "org/postgresql/util/LazyCleanerImpl", null,
                    JdkSinkBridgeTest.class.getProtectionDomain(), lazyImplBytes);
            assertFalse("LazyCleanerImpl load must NOT record unhooked async dispatcher",
                    ServerEntries.hasUnhookedAsyncDispatcher());

            byte[] pgConnBytes = generateSyntheticPgConnection();
            final byte[] hookedPgConn = entries.transform(JdkSinkBridgeTest.class.getClassLoader(),
                    "org/postgresql/jdbc/PgConnection", null,
                    JdkSinkBridgeTest.class.getProtectionDomain(), pgConnBytes);
            assertNotNull("LATCH_ON_CALL must instrument PgConnection.abort", hookedPgConn);
            assertFalse("PgConnection load alone must NOT record unhooked async dispatcher",
                    ServerEntries.hasUnhookedAsyncDispatcher());
            assertFalse("PgConnection load alone must NOT latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());

            ClassLoader connLoader = new ClassLoader(JdkSinkBridgeTest.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    if ("org.postgresql.jdbc.PgConnection".equals(name)) {
                        Class<?> c = findLoadedClass(name);
                        if (c == null) {
                            c = defineClass(name, hookedPgConn, 0, hookedPgConn.length);
                        }
                        if (resolve) {
                            resolveClass(c);
                        }
                        return c;
                    }
                    return super.loadClass(name, resolve);
                }
            };
            Class<?> pgConnClass = connLoader.loadClass("org.postgresql.jdbc.PgConnection");
            Object pgConn = pgConnClass.getDeclaredConstructor().newInstance();
            // Synchronous 0-arg abort() does not take an Executor and must NOT latch.
            RequestGate.open("pgconn-sync-abort", null);
            Object syncTok = RequestGate.enter();
            try {
                pgConnClass.getMethod("abort").invoke(pgConn);
            } finally {
                RequestGate.exit(syncTok);
            }
            assertFalse("synchronous 0-arg PgConnection.abort() must NOT latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            RequestGate.WindowOutcome syncOutcome = RequestGate.awaitWindow(
                    TimeUnit.MILLISECONDS.toNanos(1000), true);
            assertTrue("synchronous 0-arg PgConnection.abort() must NOT contaminate window",
                    syncOutcome.contaminations.isEmpty());

            RequestGate.open("pgconn-abort", null);
            Object tok = RequestGate.enter();
            try {
                pgConnClass.getMethod("abort", Executor.class).invoke(pgConn, (Executor) Runnable::run);
            } finally {
                RequestGate.exit(tok);
            }
            assertTrue("calling PgConnection.abort(Executor) must latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            RequestGate.WindowOutcome outcome = RequestGate.awaitWindow(
                    TimeUnit.MILLISECONDS.toNanos(1000), true);
            assertFalse("calling PgConnection.abort(Executor) in-window must contaminate window",
                    outcome.contaminations.isEmpty());
        } finally {
            plain.shutdownNow();
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(savedUnhooked);
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(savedLatch);
            RequestGate.disarm();
        }
    }

    @Test
    public void springFutureUtilsRewritesCompleteAsyncAndKeepsAsyncExecutorsTrue() throws Exception {
        boolean savedLatch = KeployDedupAgent.observedPreCapturedUntrackedExecutor.get();
        java.util.Set<String> savedUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
        try {
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            ServerEntries.restoreUnhookedAsyncDispatchers(java.util.Collections.<String>emptySet());
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries entries = new ServerEntries(true);

            byte[] fuBytes = generateSyntheticFutureUtils(false);
            byte[] rewritten = entries.transform(JdkSinkBridgeTest.class.getClassLoader(),
                    "org/springframework/util/concurrent/FutureUtils", null,
                    JdkSinkBridgeTest.class.getProtectionDomain(), fuBytes);
            assertNotNull("FutureUtils must be rewritten by ServerEntries", rewritten);
            assertFalse("rewritten FutureUtils must NOT record unhooked async dispatcher",
                    ServerEntries.hasUnhookedAsyncDispatcher());
            assertFalse("rewritten FutureUtils must NOT latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());

            // Verify bytecode rewrote CompletableFuture.completeAsync to RequestGate.completeAsync.
            final boolean[] sawGateCompleteAsync = {false};
            final boolean[] sawRawCompleteAsync = {false};
            new org.objectweb.asm.ClassReader(rewritten).accept(new org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String mname, String mdesc, boolean itf) {
                            if ("completeAsync".equals(mname)) {
                                if ("io/keploy/dedup/RequestGate".equals(owner)) {
                                    sawGateCompleteAsync[0] = true;
                                } else if ("java/util/concurrent/CompletableFuture".equals(owner)) {
                                    sawRawCompleteAsync[0] = true;
                                }
                            }
                        }
                    };
                }
            }, 0);
            assertTrue("FutureUtils must call RequestGate.completeAsync", sawGateCompleteAsync[0]);
            assertFalse("FutureUtils must have no raw CompletableFuture.completeAsync left", sawRawCompleteAsync[0]);

            // Double-transforming already-rewritten FutureUtils bytes must be a no-op
            // (no false-positive latch).
            byte[] secondPass = entries.transform(JdkSinkBridgeTest.class.getClassLoader(),
                    "org/springframework/util/concurrent/FutureUtils", null,
                    JdkSinkBridgeTest.class.getProtectionDomain(), rewritten);
            assertNull("already-rewritten FutureUtils should return null on second transform", secondPass);
            assertFalse("already-rewritten FutureUtils must NOT record unhooked async dispatcher",
                    ServerEntries.hasUnhookedAsyncDispatcher());

            // Retransformation (non-null classBeingRedefined -> changedAgain) must re-rewrite
            // fresh bytecode cleanly and keep asyncExecutors=true.
            byte[] retransformed = entries.transform(JdkSinkBridgeTest.class.getClassLoader(),
                    "org/springframework/util/concurrent/FutureUtils", Object.class,
                    JdkSinkBridgeTest.class.getProtectionDomain(), fuBytes);
            assertNotNull("retransformed FutureUtils must be rewritten again", retransformed);
            assertFalse("retransformed clean FutureUtils must NOT record unhooked async dispatcher",
                    ServerEntries.hasUnhookedAsyncDispatcher());

            // Negative fail-closed row: if a future Spring version ever adds an unrewritten
            // ForkJoinTask.fork inside FutureUtils, scanRemainingDispatchPrimitives still
            // latches asyncExecutors=false (both on initial load and retransformation).
            ServerEntries.restoreUnhookedAsyncDispatchers(java.util.Collections.<String>emptySet());
            byte[] badFuBytes = generateSyntheticFutureUtils(true);
            entries.transform(JdkSinkBridgeTest.class.getClassLoader(),
                    "org/springframework/util/concurrent/FutureUtils", null,
                    JdkSinkBridgeTest.class.getProtectionDomain(), badFuBytes);
            assertTrue("FutureUtils with unrewritten ForkJoinTask.fork must fail closed",
                    ServerEntries.hasUnhookedAsyncDispatcher());

            ServerEntries.restoreUnhookedAsyncDispatchers(java.util.Collections.<String>emptySet());
            entries.transform(JdkSinkBridgeTest.class.getClassLoader(),
                    "org/springframework/util/concurrent/FutureUtils", Object.class,
                    JdkSinkBridgeTest.class.getProtectionDomain(), badFuBytes);
            assertTrue("retransformed FutureUtils with ForkJoinTask.fork must fail closed",
                    ServerEntries.hasUnhookedAsyncDispatcher());

            // Negative fail-closed row: FutureUtils without a rewritable completeAsync call site
            // (e.g. a future Spring implementation delegating via ForkJoinPool.invoke) must record
            // an unhooked async dispatcher on BOTH initial load and retransformation.
            byte[] noCaWithFjpInvoke = generateSyntheticFutureUtilsNoCompleteAsync(true, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(java.util.Collections.<String>emptySet());
            assertNull("FutureUtils without completeAsync should not rewrite on first load",
                    entries.transform(JdkSinkBridgeTest.class.getClassLoader(),
                            "org/springframework/util/concurrent/FutureUtils", null,
                            JdkSinkBridgeTest.class.getProtectionDomain(), noCaWithFjpInvoke));
            assertTrue("FutureUtils without completeAsync must fail closed on first load",
                    ServerEntries.hasUnhookedAsyncDispatcher());

            ServerEntries.restoreUnhookedAsyncDispatchers(java.util.Collections.<String>emptySet());
            assertNull("FutureUtils without completeAsync should not rewrite on retransform",
                    entries.transform(JdkSinkBridgeTest.class.getClassLoader(),
                            "org/springframework/util/concurrent/FutureUtils", Object.class,
                            JdkSinkBridgeTest.class.getProtectionDomain(), noCaWithFjpInvoke));
            assertTrue("FutureUtils without completeAsync must fail closed on retransform",
                    ServerEntries.hasUnhookedAsyncDispatcher());

            // Negative fail-closed row: carriesFutureUtilsRewrite must require RequestGate.completeAsync
            // specifically, not any unrelated RequestGate INVOKESTATIC call.
            byte[] unrelatedGateCall = generateSyntheticFutureUtilsNoCompleteAsync(false, true);
            ServerEntries.restoreUnhookedAsyncDispatchers(java.util.Collections.<String>emptySet());
            assertNull("FutureUtils with unrelated RequestGate call must not look rewritten",
                    entries.transform(JdkSinkBridgeTest.class.getClassLoader(),
                            "org/springframework/util/concurrent/FutureUtils", null,
                            JdkSinkBridgeTest.class.getProtectionDomain(), unrelatedGateCall));
            assertTrue("FutureUtils with unrelated RequestGate call must record unhooked dispatcher",
                    ServerEntries.hasUnhookedAsyncDispatcher());

            // Negative fail-closed row: retransformation and initial load with already-rewritten
            // FutureUtils bytes plus an unrewritten ForkJoinPool.invoke primitive must still run
            // scanRemainingDispatchPrimitives and fail closed.
            byte[] rewrittenWithInvoke = generateSyntheticAlreadyRewrittenFutureUtilsWithFjpInvoke();
            ServerEntries.restoreUnhookedAsyncDispatchers(java.util.Collections.<String>emptySet());
            assertNull("already-rewritten FutureUtils with extra invoke returns null on first load",
                    entries.transform(JdkSinkBridgeTest.class.getClassLoader(),
                            "org/springframework/util/concurrent/FutureUtils", null,
                            JdkSinkBridgeTest.class.getProtectionDomain(), rewrittenWithInvoke));
            assertTrue("already-rewritten FutureUtils with extra invoke must fail closed on first load",
                    ServerEntries.hasUnhookedAsyncDispatcher());

            ServerEntries.restoreUnhookedAsyncDispatchers(java.util.Collections.<String>emptySet());
            assertNull("already-rewritten FutureUtils with extra invoke returns null on retransform",
                    entries.transform(JdkSinkBridgeTest.class.getClassLoader(),
                            "org/springframework/util/concurrent/FutureUtils", Object.class,
                            JdkSinkBridgeTest.class.getProtectionDomain(), rewrittenWithInvoke));
            assertTrue("already-rewritten FutureUtils with extra invoke must fail closed on retransform",
                    ServerEntries.hasUnhookedAsyncDispatcher());

            // Negative fail-closed row: if wrapExecutorCalls throws on retransformation of
            // FutureUtils (e.g. malformed bytecode), changedAgain must latch asyncHookFailed
            // and record the unhooked dispatcher.
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(java.util.Collections.<String>emptySet());
            assertNull("corrupt FutureUtils bytes on retransform should return null",
                    entries.transform(JdkSinkBridgeTest.class.getClassLoader(),
                            "org/springframework/util/concurrent/FutureUtils", Object.class,
                            JdkSinkBridgeTest.class.getProtectionDomain(), new byte[] {0x00, 0x01, 0x02}));
            assertTrue("throw during FutureUtils retransform must set hadAsyncHookFailure",
                    ServerEntries.hadAsyncHookFailure());
            assertTrue("throw during FutureUtils retransform must record unhooked dispatcher",
                    ServerEntries.hasUnhookedAsyncDispatcher());
        } finally {
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(savedUnhooked);
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(savedLatch);
            RequestGate.disarm();
        }
    }

    @Test
    public void springTaskExecutorAdapterIsHookedVerifiedInOrderedPoolsAndExemptAsMethodRef() throws Exception {
        boolean savedLatch = KeployDedupAgent.observedPreCapturedUntrackedExecutor.get();
        java.util.Set<String> savedUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
        ExecutorService safePool = new java.util.concurrent.ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        ExecutorService orderedPool = new java.util.concurrent.ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new java.util.concurrent.PriorityBlockingQueue<>());
        final String adapterInternal = "org/springframework/core/task/support/TaskExecutorAdapter";
        final String adapterBinary = "org.springframework.core.task.support.TaskExecutorAdapter";
        try {
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            ServerEntries.restoreUnhookedAsyncDispatchers(java.util.Collections.<String>emptySet());
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.unmarkSpringExecutorHookedForTests(adapterBinary);

            ServerEntries entries = new ServerEntries(true);
            byte[] rawAdapter = generateSyntheticTaskExecutorAdapter(adapterInternal, false);
            final byte[] hookedAdapter = entries.transform(JdkSinkBridgeTest.class.getClassLoader(),
                    adapterInternal, null, JdkSinkBridgeTest.class.getProtectionDomain(), rawAdapter);
            assertNotNull("ServerEntries.addAsync must instrument TaskExecutorAdapter", hookedAdapter);
            assertTrue("ServerEntries must record TaskExecutorAdapter as hooked",
                    ServerEntries.isSpringExecutorHooked(adapterBinary));

            // Verify hooked bytecode carries ASYNC_RENAMED execute and submit.
            final java.util.Set<String> methods = new java.util.HashSet<>();
            new org.objectweb.asm.ClassReader(hookedAdapter).accept(new org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                    methods.add(name);
                    return null;
                }
            }, 0);
            assertTrue("hooked TaskExecutorAdapter must wrap execute",
                    methods.contains(ServerEntries.ASYNC_RENAMED + "execute"));
            assertTrue("hooked TaskExecutorAdapter must wrap submit",
                    methods.contains(ServerEntries.ASYNC_RENAMED + "submit"));

            final byte[] subAdapter = generateSyntheticTaskExecutorAdapter(
                    "com/example/CustomTaskExecutorAdapter", true);
            ClassLoader cl = new ClassLoader(JdkSinkBridgeTest.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    byte[] bytes = null;
                    if (adapterBinary.equals(name)) {
                        bytes = hookedAdapter;
                    } else if ("com.example.CustomTaskExecutorAdapter".equals(name)) {
                        bytes = subAdapter;
                    }
                    if (bytes != null) {
                        Class<?> c = findLoadedClass(name);
                        if (c == null) {
                            c = defineClass(name, bytes, 0, bytes.length);
                        }
                        if (resolve) {
                            resolveClass(c);
                        }
                        return c;
                    }
                    return super.loadClass(name, resolve);
                }
            };
            Class<?> adapterCls = cl.loadClass(adapterBinary);
            Class<?> subCls = cl.loadClass("com.example.CustomTaskExecutorAdapter");
            Object safeAdapter = adapterCls.getConstructor(Executor.class).newInstance(safePool);
            Object orderedAdapter = adapterCls.getConstructor(Executor.class).newInstance(orderedPool);
            Object overridingAdapter = subCls.getConstructor(Executor.class).newInstance(safePool);

            assertTrue("OrderedPools.isHookedAndVerifiedSpringExecutor must accept safe TaskExecutorAdapter",
                    OrderedPools.isHookedAndVerifiedSpringExecutor(safeAdapter));
            assertTrue("OrderedPools.isHookedSpringExecutorOrPendingInit must accept safe TaskExecutorAdapter",
                    OrderedPools.isHookedSpringExecutorOrPendingInit(safeAdapter));
            assertFalse("TaskExecutorAdapter wrapping PriorityBlockingQueue pool must fail closed",
                    OrderedPools.isHookedAndVerifiedSpringExecutor(orderedAdapter));
            assertFalse("TaskExecutorAdapter wrapping PriorityBlockingQueue pool must fail closed (orPendingInit)",
                    OrderedPools.isHookedSpringExecutorOrPendingInit(orderedAdapter));
            assertFalse("TaskExecutorAdapter subclass overriding execute must fail closed",
                    OrderedPools.isHookedAndVerifiedSpringExecutor(overridingAdapter));
            assertFalse("TaskExecutorAdapter subclass overriding execute must fail closed (orPendingInit)",
                    OrderedPools.isHookedSpringExecutorOrPendingInit(overridingAdapter));

            // SimpleApplicationEventMulticaster.setTaskExecutor(safeAdapter) must keep asyncExecutors=true.
            RequestGate.noteSpringMulticasterTaskExecutor(safeAdapter);
            assertFalse("multicaster with safe TaskExecutorAdapter must NOT latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());

            // Method reference TaskExecutorAdapter::execute must be recognized as a hooked Spring owner
            // (not rewritten by wrapExecutorCalls), whereas a custom Executor::execute IS rewritten.
            byte[] springRefBytes = generateExecutorMethodRefClass("com/example/SpringAdapterRef", adapterInternal);
            assertNull("TaskExecutorAdapter::execute method reference must not be re-wrapped",
                    ServerEntries.wrapExecutorCalls(springRefBytes));
            byte[] customRefBytes = generateExecutorMethodRefClass("com/example/CustomExecRef",
                    "com/example/CustomExec");
            assertNotNull("non-Spring Executor::execute method reference must be wrapped",
                    ServerEntries.wrapExecutorCalls(customRefBytes));
        } finally {
            safePool.shutdownNow();
            orderedPool.shutdownNow();
            ServerEntries.unmarkSpringExecutorHookedForTests(adapterBinary);
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(savedUnhooked);
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(savedLatch);
            RequestGate.disarm();
        }
    }

    public static final class TenantRunnable implements Runnable {
        public final String tenant;
        public final CountDownLatch ran = new CountDownLatch(1);

        public TenantRunnable(String tenant) {
            this.tenant = tenant;
        }

        @Override
        public void run() {
            ran.countDown();
        }
    }

    public static class DoExecuteCastingAdapter extends TaskExecutorAdapter {
        public static final AtomicReference<String> SEEN = new AtomicReference<>();

        public DoExecuteCastingAdapter(Executor concurrentExecutor) {
            super(concurrentExecutor);
        }

        @Override
        protected void doExecute(Executor executor, TaskDecorator decorator, Runnable runnable) {
            TenantRunnable t = (TenantRunnable) runnable;
            SEEN.set(t.tenant);
            executor.execute(runnable);
        }
    }

    public static class DoExecuteRoutingAdapter extends TaskExecutorAdapter {
        public static volatile Executor route;

        public DoExecuteRoutingAdapter(Executor concurrentExecutor) {
            super(concurrentExecutor);
        }

        @Override
        protected void doExecute(Executor executor, TaskDecorator decorator, Runnable runnable) {
            route.execute(runnable);
        }
    }

    private static byte[] readClassBytes(Class<?> c) throws Exception {
        String res = c.getName().replace('.', '/') + ".class";
        try (InputStream in = c.getClassLoader().getResourceAsStream(res)) {
            assertNotNull("class bytes must be readable for " + c.getName(), in);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    @Test
    public void springTaskExecutorAdapterDoExecuteOverrideFailsClosedWithoutCastOrRoutingLeak() throws Exception {
        final String teaInternal = "org/springframework/core/task/support/TaskExecutorAdapter";
        final String teaBinary = "org.springframework.core.task.support.TaskExecutorAdapter";
        boolean savedLatch = KeployDedupAgent.observedPreCapturedUntrackedExecutor.get();
        java.util.Set<String> savedUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
        ExecutorService safePool = new java.util.concurrent.ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<Runnable>());
        final AtomicReference<Class<?>> routedTaskClass = new AtomicReference<>();
        ExecutorService otherPool = new java.util.concurrent.ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<Runnable>()) {
            @Override
            protected void beforeExecute(Thread t, Runnable r) {
                routedTaskClass.set(r.getClass());
            }
        };
        try {
            DoExecuteCastingAdapter.SEEN.set(null);
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(java.util.Collections.<String>emptySet());
            ServerEntries.unmarkSpringExecutorHookedForTests(teaBinary);

            byte[] rawTea = readClassBytes(TaskExecutorAdapter.class);
            byte[] hookedTea = new ServerEntries(true).transform(JdkSinkBridgeTest.class.getClassLoader(),
                    teaInternal, null, JdkSinkBridgeTest.class.getProtectionDomain(), rawTea);
            assertNotNull("real Spring TaskExecutorAdapter must be instrumented", hookedTea);
            assertTrue(ServerEntries.isSpringExecutorHooked(teaBinary));

            final java.util.Map<String, byte[]> defs = new java.util.HashMap<>();
            defs.put(teaBinary, hookedTea);
            defs.put(DoExecuteCastingAdapter.class.getName(), readClassBytes(DoExecuteCastingAdapter.class));
            defs.put(DoExecuteRoutingAdapter.class.getName(), readClassBytes(DoExecuteRoutingAdapter.class));
            ClassLoader cl = new ClassLoader(JdkSinkBridgeTest.class.getClassLoader()) {
                @Override
                protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    byte[] b = defs.get(name);
                    if (b != null) {
                        Class<?> c = findLoadedClass(name);
                        if (c == null) {
                            c = defineClass(name, b, 0, b.length);
                        }
                        if (resolve) {
                            resolveClass(c);
                        }
                        return c;
                    }
                    return super.loadClass(name, resolve);
                }
            };
            Class<?> castingCls = cl.loadClass(DoExecuteCastingAdapter.class.getName());
            Class<?> routingCls = cl.loadClass(DoExecuteRoutingAdapter.class.getName());
            assertEquals("hooked TaskExecutorAdapter must be the subclass superclass",
                    cl, castingCls.getSuperclass().getClassLoader());
            Object casting = castingCls.getConstructor(Executor.class).newInstance(safePool);
            Object routing = routingCls.getConstructor(Executor.class).newInstance(safePool);
            routingCls.getField("route").set(null, otherPool);

            assertFalse("doExecute(Executor,TaskDecorator,Runnable) casting override must fail closed",
                    OrderedPools.isHookedAndVerifiedSpringExecutor(casting));
            assertFalse("doExecute casting override must fail closed (orPendingInit)",
                    OrderedPools.isHookedSpringExecutorOrPendingInit(casting));
            assertFalse("doExecute routing override must fail closed",
                    OrderedPools.isHookedAndVerifiedSpringExecutor(routing));
            assertFalse("doExecute routing override must fail closed (orPendingInit)",
                    OrderedPools.isHookedSpringExecutorOrPendingInit(routing));
            assertTrue("otherPool with beforeExecute hook must be rejected by OrderedPools",
                    OrderedPools.orders(otherPool));

            // 1. Casting subclass inside an armed window must receive its original TenantRunnable
            // (no ClassCastException) and contaminate the window as untracked-executor.
            RequestGate.open("tea-doexecute-cast", null);
            Object tok = RequestGate.enter();
            TenantRunnable t1 = new TenantRunnable("tenant-1");
            try {
                castingCls.getMethod("execute", Runnable.class).invoke(casting, t1);
            } catch (InvocationTargetException e) {
                fail("doExecute override must not receive Keploy wrapper or throw: " + e.getCause());
            } finally {
                RequestGate.exit(tok);
            }
            assertTrue("casting task must run", t1.ran.await(5, TimeUnit.SECONDS));
            assertEquals("tenant-1",
                    ((AtomicReference<?>) castingCls.getField("SEEN").get(null)).get());
            RequestGate.WindowOutcome castOut = RequestGate.awaitWindow(TimeUnit.SECONDS.toNanos(5), true);
            assertFalse("casting doExecute override window must record untracked-executor contamination",
                    castOut.contaminations.isEmpty());

            // 2. Routing subclass inside an armed window must pass the app's own TenantRunnable
            // to the routed pool (never RequestGate$Handed) and contaminate the window.
            RequestGate.open("tea-doexecute-route", null);
            tok = RequestGate.enter();
            TenantRunnable t2 = new TenantRunnable("tenant-2");
            try {
                routingCls.getMethod("execute", Runnable.class).invoke(routing, t2);
            } catch (InvocationTargetException e) {
                fail("routing doExecute override must not throw: " + e.getCause());
            } finally {
                RequestGate.exit(tok);
            }
            assertTrue("routed task must run", t2.ran.await(5, TimeUnit.SECONDS));
            assertEquals("routed pool beforeExecute must see app task, not Keploy wrapper",
                    TenantRunnable.class, routedTaskClass.get());
            RequestGate.WindowOutcome routeOut = RequestGate.awaitWindow(TimeUnit.SECONDS.toNanos(5), true);
            assertFalse("routing doExecute override window must record untracked-executor contamination",
                    routeOut.contaminations.isEmpty());
        } finally {
            safePool.shutdownNow();
            otherPool.shutdownNow();
            ServerEntries.unmarkSpringExecutorHookedForTests(teaBinary);
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(savedUnhooked);
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(savedLatch);
            RequestGate.disarm();
        }
    }

    @Test
    public void springTaskExecutorAdapterUninspectableSubclassFailsClosed() throws Exception {
        final String teaInternal = "org/springframework/core/task/support/TaskExecutorAdapter";
        final String teaBinary = "org.springframework.core.task.support.TaskExecutorAdapter";
        final String subInternal = "io/keploy/dedup/SyntheticUninspectableAdapter";
        final String subBinary = "io.keploy.dedup.SyntheticUninspectableAdapter";
        Set<String> savedUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
        ExecutorService safePool = Executors.newSingleThreadExecutor();
        try {
            ServerEntries.setHookStatusForTests(true, true, true, true, true);
            ServerEntries.markSpringExecutorHookedForTests(teaBinary);

            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
            cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, subInternal, null, teaInternal, null);
            MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/util/concurrent/Executor;)V", null, null);
            init.visitCode();
            init.visitVarInsn(Opcodes.ALOAD, 0);
            init.visitVarInsn(Opcodes.ALOAD, 1);
            init.visitMethodInsn(Opcodes.INVOKESPECIAL, teaInternal, "<init>", "(Ljava/util/concurrent/Executor;)V", false);
            init.visitInsn(Opcodes.RETURN);
            init.visitMaxs(0, 0);
            init.visitEnd();
            // Method referencing a runtime-missing type causes Class.getDeclaredMethods()
            // to throw NoClassDefFoundError; declaresNamed and OrderedPools must fail closed.
            MethodVisitor missing = cw.visitMethod(Opcodes.ACC_PUBLIC, "helperWithMissingType",
                    "()Lio/keploy/dedup/MissingRuntimeTypeForDeclaresNamed;", null, null);
            missing.visitCode();
            missing.visitInsn(Opcodes.ACONST_NULL);
            missing.visitInsn(Opcodes.ARETURN);
            missing.visitMaxs(0, 0);
            missing.visitEnd();
            cw.visitEnd();
            final byte[] subBytes = cw.toByteArray();

            ClassLoader cl = new ClassLoader(JdkSinkBridgeTest.class.getClassLoader()) {
                @Override
                protected Class<?> findClass(String name) throws ClassNotFoundException {
                    if (subBinary.equals(name)) {
                        return defineClass(name, subBytes, 0, subBytes.length);
                    }
                    throw new ClassNotFoundException(name);
                }
            };
            Class<?> subCls = cl.loadClass(subBinary);
            Object subInst = subCls.getConstructor(Executor.class).newInstance(safePool);

            assertTrue("declaresNamed must fail closed when getDeclaredMethods throws NoClassDefFoundError",
                    OrderedPools.declaresNamed(subCls, "doExecute"));
            assertFalse("uninspectable TaskExecutorAdapter subclass must fail closed",
                    OrderedPools.isHookedAndVerifiedSpringExecutor(subInst));
            assertFalse("uninspectable TaskExecutorAdapter subclass must fail closed (orPendingInit)",
                    OrderedPools.isHookedSpringExecutorOrPendingInit(subInst));
        } finally {
            safePool.shutdownNow();
            ServerEntries.unmarkSpringExecutorHookedForTests(teaBinary);
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(savedUnhooked);
        }
    }

    private static byte[] generateSimpleClass(String internalName) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateSyntheticPgConnection() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "org/postgresql/jdbc/PgConnection", null, "java/lang/Object", null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        MethodVisitor syncAbort = cw.visitMethod(Opcodes.ACC_PUBLIC, "abort", "()V", null, null);
        syncAbort.visitCode();
        syncAbort.visitInsn(Opcodes.RETURN);
        syncAbort.visitMaxs(0, 0);
        syncAbort.visitEnd();
        MethodVisitor abort = cw.visitMethod(Opcodes.ACC_PUBLIC, "abort", "(Ljava/util/concurrent/Executor;)V", null, null);
        abort.visitCode();
        abort.visitInsn(Opcodes.RETURN);
        abort.visitMaxs(0, 0);
        abort.visitEnd();
        MethodVisitor timer = cw.visitMethod(Opcodes.ACC_PUBLIC, "addTimerTask", "(Ljava/util/Timer;Ljava/util/TimerTask;J)V", null, null);
        timer.visitCode();
        timer.visitVarInsn(Opcodes.ALOAD, 1);
        timer.visitVarInsn(Opcodes.ALOAD, 2);
        timer.visitVarInsn(Opcodes.LLOAD, 3);
        timer.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/Timer", "schedule", "(Ljava/util/TimerTask;J)V", false);
        timer.visitInsn(Opcodes.RETURN);
        timer.visitMaxs(0, 0);
        timer.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateSyntheticFutureUtils(boolean includeUnrewrittenFork) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "org/springframework/util/concurrent/FutureUtils", null, "java/lang/Object", null);
        MethodVisitor m1 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callAsync",
                "(Ljava/util/concurrent/CompletableFuture;Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;",
                null, null);
        m1.visitCode();
        m1.visitVarInsn(Opcodes.ALOAD, 0);
        m1.visitVarInsn(Opcodes.ALOAD, 1);
        m1.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/concurrent/CompletableFuture", "completeAsync",
                "(Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;", false);
        m1.visitInsn(Opcodes.ARETURN);
        m1.visitMaxs(0, 0);
        m1.visitEnd();
        MethodVisitor m2 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callAsync",
                "(Ljava/util/concurrent/CompletableFuture;Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;",
                null, null);
        m2.visitCode();
        m2.visitVarInsn(Opcodes.ALOAD, 0);
        m2.visitVarInsn(Opcodes.ALOAD, 1);
        m2.visitVarInsn(Opcodes.ALOAD, 2);
        m2.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/concurrent/CompletableFuture", "completeAsync",
                "(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;", false);
        m2.visitInsn(Opcodes.ARETURN);
        m2.visitMaxs(0, 0);
        m2.visitEnd();
        if (includeUnrewrittenFork) {
            MethodVisitor m3 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "bad",
                    "(Ljava/util/concurrent/ForkJoinTask;)Ljava/util/concurrent/ForkJoinTask;", null, null);
            m3.visitCode();
            m3.visitVarInsn(Opcodes.ALOAD, 0);
            m3.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/concurrent/ForkJoinTask", "fork",
                    "()Ljava/util/concurrent/ForkJoinTask;", false);
            m3.visitInsn(Opcodes.ARETURN);
            m3.visitMaxs(0, 0);
            m3.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateSyntheticFutureUtilsNoCompleteAsync(
            boolean includeUnrewrittenInvoke, boolean includeOtherGateCall) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "org/springframework/util/concurrent/FutureUtils",
                null, "java/lang/Object", null);
        if (includeUnrewrittenInvoke) {
            MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callAsync",
                    "(Ljava/util/concurrent/ForkJoinPool;Ljava/util/concurrent/ForkJoinTask;)Ljava/lang/Object;",
                    null, null);
            m.visitCode();
            m.visitVarInsn(Opcodes.ALOAD, 0);
            m.visitVarInsn(Opcodes.ALOAD, 1);
            m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/concurrent/ForkJoinPool", "invoke",
                    "(Ljava/util/concurrent/ForkJoinTask;)Ljava/lang/Object;", false);
            m.visitInsn(Opcodes.ARETURN);
            m.visitMaxs(0, 0);
            m.visitEnd();
        }
        if (includeOtherGateCall) {
            MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "touchGate",
                    "()Ljava/lang/Object;", null, null);
            m.visitCode();
            m.visitMethodInsn(Opcodes.INVOKESTATIC, "io/keploy/dedup/RequestGate", "enter",
                    "()Ljava/lang/Object;", false);
            m.visitInsn(Opcodes.ARETURN);
            m.visitMaxs(0, 0);
            m.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateSyntheticAlreadyRewrittenFutureUtilsWithFjpInvoke() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "org/springframework/util/concurrent/FutureUtils",
                null, "java/lang/Object", null);
        MethodVisitor m1 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callAsync",
                "(Ljava/util/concurrent/CompletableFuture;Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;",
                null, null);
        m1.visitCode();
        m1.visitVarInsn(Opcodes.ALOAD, 0);
        m1.visitVarInsn(Opcodes.ALOAD, 1);
        m1.visitMethodInsn(Opcodes.INVOKESTATIC, "io/keploy/dedup/RequestGate", "completeAsync",
                "(Ljava/util/concurrent/CompletableFuture;Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;",
                false);
        m1.visitInsn(Opcodes.ARETURN);
        m1.visitMaxs(0, 0);
        m1.visitEnd();
        MethodVisitor m2 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "extraInvoke",
                "(Ljava/util/concurrent/ForkJoinPool;Ljava/util/concurrent/ForkJoinTask;)Ljava/lang/Object;",
                null, null);
        m2.visitCode();
        m2.visitVarInsn(Opcodes.ALOAD, 0);
        m2.visitVarInsn(Opcodes.ALOAD, 1);
        m2.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/concurrent/ForkJoinPool", "invoke",
                "(Ljava/util/concurrent/ForkJoinTask;)Ljava/lang/Object;", false);
        m2.visitInsn(Opcodes.ARETURN);
        m2.visitMaxs(0, 0);
        m2.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateSyntheticTaskExecutorAdapter(String internalName, boolean asSubclass) {
        String superName = asSubclass
                ? "org/springframework/core/task/support/TaskExecutorAdapter"
                : "java/lang/Object";
        String[] ifaces = asSubclass ? null : new String[] {"java/util/concurrent/Executor"};
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, superName, ifaces);
        if (!asSubclass) {
            cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "concurrentExecutor",
                    "Ljava/util/concurrent/Executor;", null, null).visitEnd();
        }
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>",
                "(Ljava/util/concurrent/Executor;)V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        if (asSubclass) {
            init.visitVarInsn(Opcodes.ALOAD, 1);
            init.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>",
                    "(Ljava/util/concurrent/Executor;)V", false);
        } else {
            init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            init.visitVarInsn(Opcodes.ALOAD, 0);
            init.visitVarInsn(Opcodes.ALOAD, 1);
            init.visitFieldInsn(Opcodes.PUTFIELD, internalName, "concurrentExecutor",
                    "Ljava/util/concurrent/Executor;");
        }
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        MethodVisitor exec = cw.visitMethod(Opcodes.ACC_PUBLIC, "execute", "(Ljava/lang/Runnable;)V", null, null);
        exec.visitCode();
        if (asSubclass) {
            exec.visitVarInsn(Opcodes.ALOAD, 0);
            exec.visitVarInsn(Opcodes.ALOAD, 1);
            exec.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "execute", "(Ljava/lang/Runnable;)V", false);
        } else {
            exec.visitVarInsn(Opcodes.ALOAD, 0);
            exec.visitFieldInsn(Opcodes.GETFIELD, internalName, "concurrentExecutor",
                    "Ljava/util/concurrent/Executor;");
            exec.visitVarInsn(Opcodes.ALOAD, 1);
            exec.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/concurrent/Executor", "execute",
                    "(Ljava/lang/Runnable;)V", true);
        }
        exec.visitInsn(Opcodes.RETURN);
        exec.visitMaxs(0, 0);
        exec.visitEnd();

        if (!asSubclass) {
            MethodVisitor sub = cw.visitMethod(Opcodes.ACC_PUBLIC, "submit",
                    "(Ljava/lang/Runnable;)Ljava/util/concurrent/Future;", null, null);
            sub.visitCode();
            sub.visitInsn(Opcodes.ACONST_NULL);
            sub.visitInsn(Opcodes.ARETURN);
            sub.visitMaxs(0, 0);
            sub.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateExecutorMethodRefClass(String internalName, String ownerInternal) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "make",
                "(L" + ownerInternal + ";)Ljava/util/function/Consumer;", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        org.objectweb.asm.Handle bsm = new org.objectweb.asm.Handle(
                Opcodes.H_INVOKESTATIC,
                "java/lang/invoke/LambdaMetafactory",
                "metafactory",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                        + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;"
                        + "Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
                false);
        org.objectweb.asm.Handle target = new org.objectweb.asm.Handle(
                Opcodes.H_INVOKEVIRTUAL, ownerInternal, "execute", "(Ljava/lang/Runnable;)V", false);
        mv.visitInvokeDynamicInsn("accept", "(L" + ownerInternal + ";)Ljava/util/function/Consumer;",
                bsm, Type.getMethodType("(Ljava/lang/Object;)V"), target,
                Type.getMethodType("(Ljava/lang/Runnable;)V"));
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}

package io.keploy.dedup;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import org.example.servers.SessionExpiryApp;
import org.jacoco.agent.AgentJar;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Unit and forked-JVM tests for container session-listener dispatch hooks
 * across Tomcat, Jetty, and Undertow.
 */
public class SessionListenerHookTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void enterSessionListenerContaminatesAndLatchesOutsideRequestButIsNoOpInsideRequestOrJob() {
        boolean savedLatch = KeployDedupAgent.observedPreCapturedUntrackedExecutor.get();
        KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
        RequestGate.disarm();
        try {
            // 1. Armed, outside any request or job: contaminates open window AND latches asyncExecutors=false.
            RequestGate.open("sess-bg", null);
            JobGate.open();
            Object listener = new Object();
            Object token = RequestGate.enterSessionListener(listener, "sessionDestroyed", false);
            assertNotNull("background session listener must return tracking token", token);
            assertTrue("background session listener must latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            assertEquals("JobGate activeRunCount must be 1 while listener executes", 1, JobGate.activeRunCount());
            // Nested listener callback on the same thread is already inside the active JobGate run.
            assertNull("nested listener callback inside active session-listener run must be a no-op",
                    RequestGate.enterSessionListener(listener, "valueUnbound", false));
            RequestGate.exitSessionListener(token);
            assertEquals("JobGate activeRunCount must return to 0 after exit", 0, JobGate.activeRunCount());
            List<String> jobs = JobGate.close();
            assertEquals(1, jobs.size());
            assertTrue("open window must be contaminated with session-listener label, got: " + jobs,
                    jobs.get(0).startsWith("session-listener:") && jobs.get(0).endsWith("#sessionDestroyed"));

            // 2. Armed, inside a tracked HTTP request: returns null, zero latch, zero contamination.
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            RequestGate.open("sess-in-req", null);
            JobGate.open();
            Object reqToken = RequestGate.enter();
            try {
                assertNull("in-request session listener must return null",
                        RequestGate.enterSessionListener(listener, "sessionDestroyed", false));
                assertFalse("in-request session listener must not latch asyncExecutors=false",
                        KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            } finally {
                RequestGate.exit(reqToken);
            }
            assertTrue("in-request session listener must not contaminate JobGate window",
                    JobGate.close().isEmpty());

            // 3. Armed, inside an already-tracked JobGate run: returns null without creating duplicate run.
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            JobGate.open();
            Object jobToken = JobGate.enter(new Object(), "scheduled");
            try {
                assertEquals(1, JobGate.activeRunCount());
                assertNull("in-job session listener must return null",
                        RequestGate.enterSessionListener(listener, "attributeRemoved", false));
                assertEquals(1, JobGate.activeRunCount());
            } finally {
                JobGate.exit(jobToken);
            }
            JobGate.close();

            // 3b. Armed, inside an expired handed-off JobGate run (runningAttribution() == null,
            //     expiredRunningName() != null): returns null without latching or duplicating a run.
            long savedJobBudget = JobGate.handedJobMaxNanos;
            java.util.concurrent.ThreadPoolExecutor verifiedPool = new java.util.concurrent.ThreadPoolExecutor(
                    1, 1, 0L, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<Runnable>());
            try {
                JobGate.handedJobMaxNanos = TimeUnit.MILLISECONDS.toNanos(25);
                KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
                RequestGate.open("sess-expired-job", null);
                final AtomicBoolean ranInsideExpired = new AtomicBoolean(false);
                Runnable expiredHop;
                Object outerJob = JobGate.enter(new Object(), "scheduled");
                try {
                    expiredHop = RequestGate.hand(verifiedPool, () -> {
                        try {
                            Thread.sleep(60);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        assertNull("job attribution must have expired", JobGate.runningAttribution());
                        assertNotNull("expired job name must still be active on thread",
                                JobGate.expiredRunningName());
                        KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
                        assertNull("session listener inside expired job run must return null",
                                RequestGate.enterSessionListener(listener, "sessionDestroyed", false));
                        assertFalse("session listener inside expired job run must not latch asyncExecutors=false",
                                KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
                        ranInsideExpired.set(true);
                    });
                } finally {
                    JobGate.exit(outerJob);
                }
                JobGate.open();
                expiredHop.run();
                JobGate.close();
                assertTrue("expired job hop must have executed", ranInsideExpired.get());
            } finally {
                JobGate.handedJobMaxNanos = savedJobBudget;
                verifiedPool.shutdownNow();
            }

            // 4. Unarmed inside an HTTP request (e.g. warmup before arming): zero false latch.
            RequestGate.disarm();
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            Object unarmedReq = RequestGate.enter();
            try {
                assertNull("unarmed in-request session listener must not latch",
                        RequestGate.enterSessionListener(listener, "valueBound", false));
                assertFalse("unarmed in-request session listener must leave latch false",
                        KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
                // Even if armed mid-request, thread is still inside the unarmed request.
                RequestGate.arm();
                assertNull("mid-flight-armed in-request session listener must not latch",
                        RequestGate.enterSessionListener(listener, "sessionDestroyed", false));
                assertFalse("mid-flight-armed in-request session listener must leave latch false",
                        KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            } finally {
                RequestGate.exit(unarmedReq);
            }

            // 5. Unarmed outside any request: latches asyncExecutors=false and returns UNARMED_TOKEN.
            RequestGate.disarm();
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            Object unarmedBg = RequestGate.enterSessionListener(listener, "sessionDestroyed", false);
            assertNotNull("unarmed background session listener must return UNARMED_TOKEN", unarmedBg);
            assertTrue("unarmed background session listener must latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            assertTrue("unarmed in-flight count must increment while running", RequestGate.unarmedInFlight() > 0);
            RequestGate.exitSessionListener(unarmedBg);
            assertEquals("unarmed in-flight count must return to 0 after exit", 0L, RequestGate.unarmedInFlight());
        } finally {
            RequestGate.disarm();
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(savedLatch);
        }
    }

    @Test
    public void containerNativeBridgeSkipOnlyAppliesToExactInternalBridgesWhenFlagIsTrue() throws Exception {
        boolean savedLatch = KeployDedupAgent.observedPreCapturedUntrackedExecutor.get();
        KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
        RequestGate.disarm();
        try {
            // Synthesize a class with the exact internal bridge name io.undertow.servlet.core.SessionListenerBridge
            // to prove containerNative=true skips it while containerNative=false NEVER skips it.
            ClassLoader cl = new ClassLoader(SessionListenerHookTest.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    if ("io.undertow.servlet.core.SessionListenerBridge".equals(name)) {
                        Class<?> existing = findLoadedClass(name);
                        if (existing != null) {
                            return existing;
                        }
                        byte[] raw = generateEmptyClass("io/undertow/servlet/core/SessionListenerBridge");
                        Class<?> defined = defineClass(name, raw, 0, raw.length);
                        if (resolve) {
                            resolveClass(defined);
                        }
                        return defined;
                    }
                    return super.loadClass(name, resolve);
                }
            };
            Object bridge = cl.loadClass("io.undertow.servlet.core.SessionListenerBridge")
                    .getDeclaredConstructor().newInstance();

            RequestGate.open("sess-bridge", null);
            JobGate.open();
            assertNull("containerNative=true must skip exact SessionListenerBridge",
                    RequestGate.enterSessionListener(bridge, "sessionDestroyed", true));
            assertFalse("skipping SessionListenerBridge must not latch",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            assertTrue("skipping SessionListenerBridge must not contaminate window",
                    JobGate.close().isEmpty());

            // Same object on a non-containerNative (Servlet) interface MUST NOT be skipped.
            JobGate.open();
            Object tok = RequestGate.enterSessionListener(bridge, "sessionDestroyed", false);
            assertNotNull("containerNative=false must never skip any listener class", tok);
            assertTrue("containerNative=false must latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            RequestGate.exitSessionListener(tok);
            assertFalse("containerNative=false must contaminate window", JobGate.close().isEmpty());

            // Non-bridge custom object on containerNative=true MUST still latch and contaminate.
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            JobGate.open();
            Object custom = new Object();
            Object customTok = RequestGate.enterSessionListener(custom, "sessionDestroyed", true);
            assertNotNull("custom listener on containerNative=true must not be skipped", customTok);
            assertTrue("custom listener on containerNative=true must latch",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            RequestGate.exitSessionListener(customTok);
            assertFalse("custom listener on containerNative=true must contaminate window", JobGate.close().isEmpty());

            // Exact Tomcat default WsSessionListener (registered by Tomcat WsSci in Spring Boot and
            // standalone Tomcat) is skipped on Servlet interfaces (containerNative=false), while a
            // subclass MUST NOT be skipped.
            ClassLoader wsLoader = new ClassLoader(SessionListenerHookTest.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    byte[] raw = null;
                    if ("org.apache.tomcat.websocket.server.WsSessionListener".equals(name)) {
                        raw = generateEmptyClass("org/apache/tomcat/websocket/server/WsSessionListener");
                    } else if ("org.example.CustomWsSessionListener".equals(name)) {
                        raw = generateEmptySubclass("org/example/CustomWsSessionListener",
                                "org/apache/tomcat/websocket/server/WsSessionListener");
                    } else if ("io.undertow.websockets.jsr.JsrWebSocketFilter$LogoutListener".equals(name)) {
                        raw = generateEmptyClass("io/undertow/websockets/jsr/JsrWebSocketFilter$LogoutListener");
                    } else if ("org.example.CustomUndertowLogoutListener".equals(name)) {
                        raw = generateEmptySubclass("org/example/CustomUndertowLogoutListener",
                                "io/undertow/websockets/jsr/JsrWebSocketFilter$LogoutListener");
                    }
                    if (raw != null) {
                        Class<?> existing = findLoadedClass(name);
                        if (existing != null) {
                            return existing;
                        }
                        Class<?> defined = defineClass(name, raw, 0, raw.length);
                        if (resolve) {
                            resolveClass(defined);
                        }
                        return defined;
                    }
                    return super.loadClass(name, resolve);
                }
            };
            Object wsListener = wsLoader.loadClass("org.apache.tomcat.websocket.server.WsSessionListener")
                    .getDeclaredConstructor().newInstance();
            Object wsSub = wsLoader.loadClass("org.example.CustomWsSessionListener")
                    .getDeclaredConstructor().newInstance();

            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            JobGate.open();
            assertNull("exact Tomcat WsSessionListener must be skipped on Servlet interface",
                    RequestGate.enterSessionListener(wsListener, "sessionDestroyed", false));
            assertFalse("skipping Tomcat WsSessionListener must not latch",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            assertTrue("skipping Tomcat WsSessionListener must not contaminate window",
                    JobGate.close().isEmpty());

            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            JobGate.open();
            Object wsSubTok = RequestGate.enterSessionListener(wsSub, "sessionDestroyed", false);
            assertNotNull("subclass of WsSessionListener must NOT be skipped", wsSubTok);
            assertTrue("subclass of WsSessionListener must latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            RequestGate.exitSessionListener(wsSubTok);
            assertFalse("subclass of WsSessionListener must contaminate window", JobGate.close().isEmpty());

            // Exact Undertow JSR-356 JsrWebSocketFilter$LogoutListener (registered by Undertow's
            // websocket Bootstrap, by default in Spring Boot's starter-undertow) is skipped on
            // Servlet interfaces, while a subclass MUST NOT be skipped.
            Object uLogout = wsLoader.loadClass("io.undertow.websockets.jsr.JsrWebSocketFilter$LogoutListener")
                    .getDeclaredConstructor().newInstance();
            Object uLogoutSub = wsLoader.loadClass("org.example.CustomUndertowLogoutListener")
                    .getDeclaredConstructor().newInstance();

            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            JobGate.open();
            assertNull("exact Undertow JsrWebSocketFilter$LogoutListener must be skipped on Servlet interface",
                    RequestGate.enterSessionListener(uLogout, "sessionDestroyed", false));
            assertFalse("skipping Undertow LogoutListener must not latch",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            assertTrue("skipping Undertow LogoutListener must not contaminate window",
                    JobGate.close().isEmpty());

            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            JobGate.open();
            Object uLogoutSubTok = RequestGate.enterSessionListener(uLogoutSub, "sessionDestroyed", false);
            assertNotNull("subclass of Undertow LogoutListener must NOT be skipped", uLogoutSubTok);
            assertTrue("subclass of Undertow LogoutListener must latch asyncExecutors=false",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            RequestGate.exitSessionListener(uLogoutSubTok);
            assertFalse("subclass of Undertow LogoutListener must contaminate window",
                    JobGate.close().isEmpty());
        } finally {
            RequestGate.disarm();
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(savedLatch);
        }
    }

    @Test
    public void serverEntriesRewritesAllContainerDispatchClassesIncludingMultiArgAndExceptionCleanup() throws Exception {
        final ServerEntries transformer = new ServerEntries(true);
        boolean savedLatch = KeployDedupAgent.observedPreCapturedUntrackedExecutor.get();
        java.util.Set<String> savedUnhooked = ServerEntries.snapshotUnhookedAsyncDispatchers();
        try {
            String[][] cases = {
                // { dispatcherClassInternal, listenerIfaceInternal, methodName, methodDesc, argCount }
                { "org/apache/catalina/session/StandardSession",
                  "javax/servlet/http/HttpSessionListener", "sessionDestroyed",
                  "(Ljavax/servlet/http/HttpSessionEvent;)V", "1" },
                { "org/apache/catalina/session/StandardSession",
                  "jakarta/servlet/http/HttpSessionBindingListener", "valueUnbound",
                  "(Ljakarta/servlet/http/HttpSessionBindingEvent;)V", "1" },
                { "org/apache/catalina/session/StandardSession",
                  "org/apache/catalina/SessionListener", "sessionEvent",
                  "(Lorg/apache/catalina/SessionEvent;)V", "1" },
                { "org/eclipse/jetty/server/session/SessionHandler",
                  "javax/servlet/http/HttpSessionAttributeListener", "attributeRemoved",
                  "(Ljavax/servlet/http/HttpSessionBindingEvent;)V", "1" },
                { "org/eclipse/jetty/server/session/SessionHandler$2",
                  "javax/servlet/http/HttpSessionListener", "sessionDestroyed",
                  "(Ljavax/servlet/http/HttpSessionEvent;)V", "1" },
                { "org/eclipse/jetty/server/session/Session",
                  "javax/servlet/http/HttpSessionBindingListener", "valueUnbound",
                  "(Ljavax/servlet/http/HttpSessionBindingEvent;)V", "1" },
                { "org/eclipse/jetty/ee10/servlet/SessionHandler",
                  "jakarta/servlet/http/HttpSessionListener", "sessionDestroyed",
                  "(Ljakarta/servlet/http/HttpSessionEvent;)V", "1" },
                { "org/eclipse/jetty/ee11/servlet/SessionHandler",
                  "jakarta/servlet/http/HttpSessionAttributeListener", "attributeRemoved",
                  "(Ljakarta/servlet/http/HttpSessionBindingEvent;)V", "1" },
                { "org/eclipse/jetty/ee9/nested/SessionHandler$CoreSessionManager",
                  "jakarta/servlet/http/HttpSessionBindingListener", "valueUnbound",
                  "(Ljakarta/servlet/http/HttpSessionBindingEvent;)V", "1" },
                { "org/eclipse/jetty/ee8/nested/SessionHandler$CoreSessionManager",
                  "javax/servlet/http/HttpSessionListener", "sessionDestroyed",
                  "(Ljavax/servlet/http/HttpSessionEvent;)V", "1" },
                { "org/eclipse/jetty/session/AbstractSessionManager",
                  "org/eclipse/jetty/server/Session$LifeCycleListener", "onSessionDestroyed",
                  "(Lorg/eclipse/jetty/server/Session;)V", "1" },
                { "org/eclipse/jetty/session/ManagedSession",
                  "org/eclipse/jetty/server/Session$ValueListener", "onSessionAttributeUpdate",
                  "(Lorg/eclipse/jetty/server/Session;Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V", "4" },
                { "org/eclipse/jetty/session/ManagedSession",
                  "org/eclipse/jetty/server/Session$ValueListener", "onSessionActivation",
                  "(Lorg/eclipse/jetty/server/Session;)V", "1" },
                { "org/eclipse/jetty/session/ManagedSession",
                  "org/eclipse/jetty/server/Session$ValueListener", "onSessionPassivation",
                  "(Lorg/eclipse/jetty/server/Session;)V", "1" },
                { "io/undertow/servlet/core/ApplicationListeners",
                  "jakarta/servlet/http/HttpSessionListener", "sessionDestroyed",
                  "(Ljakarta/servlet/http/HttpSessionEvent;)V", "1" },
                { "io/undertow/servlet/core/SessionListenerBridge",
                  "jakarta/servlet/http/HttpSessionBindingListener", "valueUnbound",
                  "(Ljakarta/servlet/http/HttpSessionBindingEvent;)V", "1" },
                { "io/undertow/servlet/handlers/SessionRestoringHandler",
                  "jakarta/servlet/http/HttpSessionActivationListener", "sessionWillPassivate",
                  "(Ljakarta/servlet/http/HttpSessionEvent;)V", "1" },
                { "io/undertow/server/session/SessionListeners",
                  "io/undertow/server/session/SessionListener", "sessionDestroyed",
                  "(Lio/undertow/server/session/Session;Lio/undertow/server/HttpServerExchange;Lio/undertow/server/session/SessionListener$SessionDestroyedReason;)V", "3" },
                // HttpSessionIdListener: Tomcat's cluster managers change a session's id on their
                // receiver thread, outside any request.
                { "org/apache/catalina/session/StandardSession",
                  "javax/servlet/http/HttpSessionIdListener", "sessionIdChanged",
                  "(Ljavax/servlet/http/HttpSessionEvent;Ljava/lang/String;)V", "2" },
                { "org/eclipse/jetty/ee9/nested/SessionHandler$CoreSessionManager",
                  "jakarta/servlet/http/HttpSessionIdListener", "sessionIdChanged",
                  "(Ljakarta/servlet/http/HttpSessionEvent;Ljava/lang/String;)V", "2" },
            };

            for (final String[] row : cases) {
                final String dispInternal = row[0];
                final String ifaceInternal = row[1];
                final String mName = row[2];
                final String mDesc = row[3];
                final int argc = Integer.parseInt(row[4]);

                ServerEntries.setHookStatusForTests(false, false, false, false, false);
                final byte[] ifaceBytes = generateSyntheticInterface(ifaceInternal, mName, mDesc);
                final byte[] dispRaw = generateSyntheticDispatcher(dispInternal, ifaceInternal, mName, mDesc, argc);
                final byte[] dispWrapped = transformer.transform(SessionListenerHookTest.class.getClassLoader(),
                        dispInternal, null, SessionListenerHookTest.class.getProtectionDomain(), dispRaw);
                assertNotNull("must rewrite session listener dispatch in " + dispInternal, dispWrapped);
                assertTrue("rewritten class must carry bridge prefix for " + dispInternal,
                        ServerEntries.carriesSessionListenerChange(dispWrapped));
                assertFalse("must not fail hook for " + dispInternal, ServerEntries.hadAsyncHookFailure());

                // Retransform with already-wrapped bytes is idempotent (returns null);
                // retransform with raw bytes re-applies the hook!
                assertNull("retransform of already-wrapped class must be idempotent for " + dispInternal,
                        transformer.transform(SessionListenerHookTest.class.getClassLoader(), dispInternal,
                                Object.class, SessionListenerHookTest.class.getProtectionDomain(), dispWrapped));
                byte[] rewrapped = transformer.transform(SessionListenerHookTest.class.getClassLoader(), dispInternal,
                        Object.class, SessionListenerHookTest.class.getProtectionDomain(), dispRaw);
                assertNotNull("retransform of stripped class must re-apply hook for " + dispInternal, rewrapped);

                // Define synthetic interface + rewritten dispatcher in an isolated child loader and execute it!
                final org.objectweb.asm.Type[] argTypes = org.objectweb.asm.Type.getArgumentTypes(mDesc);
                ClassLoader execLoader = new ClassLoader(SessionListenerHookTest.class.getClassLoader()) {
                    @Override
                    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                        String internal = name.replace('.', '/');
                        byte[] raw = null;
                        if (ifaceInternal.equals(internal)) {
                            raw = ifaceBytes;
                        } else if (dispInternal.equals(internal)) {
                            raw = dispWrapped;
                        } else {
                            for (org.objectweb.asm.Type t : argTypes) {
                                String ti = t.getInternalName();
                                if (ti.equals(internal) && !ti.startsWith("java/")) {
                                    raw = generateEmptyClass(ti);
                                    break;
                                }
                            }
                        }
                        if (raw != null) {
                            Class<?> existing = findLoadedClass(name);
                            if (existing != null) {
                                return existing;
                            }
                            Class<?> c = defineClass(name, raw, 0, raw.length);
                            if (resolve) {
                                resolveClass(c);
                            }
                            return c;
                        }
                        return super.loadClass(name, resolve);
                    }
                };

                Class<?> ifaceCls = execLoader.loadClass(ifaceInternal.replace('/', '.'));
                Class<?> dispCls = execLoader.loadClass(dispInternal.replace('/', '.'));
                final AtomicBoolean shouldThrow = new AtomicBoolean(false);
                final AtomicInteger invocations = new AtomicInteger(0);
                final AtomicBoolean seenActiveJob = new AtomicBoolean(false);
                Object proxyListener = java.lang.reflect.Proxy.newProxyInstance(execLoader,
                        new Class<?>[] {ifaceCls},
                        (proxy, method, args) -> {
                            invocations.incrementAndGet();
                            seenActiveJob.set(JobGate.activeRunCount() > 0);
                            if (shouldThrow.get()) {
                                throw new IllegalStateException("boom-from-listener");
                            }
                            return null;
                        });
                Class<?>[] paramTypes = new Class<?>[argc + 1];
                paramTypes[0] = ifaceCls;
                Object[] invokeArgs = new Object[argc + 1];
                invokeArgs[0] = proxyListener;
                for (int i = 0; i < argc; i++) {
                    paramTypes[i + 1] = execLoader.loadClass(argTypes[i].getClassName());
                    invokeArgs[i + 1] = null;
                }
                Method dispatchMethod = dispCls.getMethod("dispatch", paramTypes);

                // (a) Background call (armed, outside window/job) -> contaminates window & latches.
                RequestGate.disarm();
                KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
                RequestGate.open("bg-" + dispInternal, null);
                JobGate.open();
                dispatchMethod.invoke(null, invokeArgs);
                assertEquals(1, invocations.get());
                assertTrue("JobGate run must be active during listener execution for " + dispInternal,
                        seenActiveJob.get());
                assertEquals("JobGate run must exit cleanly after normal return for " + dispInternal,
                        0, JobGate.activeRunCount());
                assertTrue("background listener call must latch asyncExecutors=false for " + dispInternal,
                        KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
                List<String> contam = JobGate.close();
                assertTrue("open window must be contaminated for " + dispInternal + ": " + contam,
                        !contam.isEmpty() && contam.get(0).startsWith("session-listener:")
                                && contam.get(0).endsWith("#" + mName));

                // (b) Exception path: try/finally must exit JobGate and propagate the original exception!
                shouldThrow.set(true);
                JobGate.open();
                try {
                    dispatchMethod.invoke(null, invokeArgs);
                    fail("expected listener exception to propagate for " + dispInternal);
                } catch (InvocationTargetException expected) {
                    assertTrue("expected IllegalStateException, got " + expected.getCause(),
                            expected.getCause() instanceof IllegalStateException);
                    assertEquals("boom-from-listener", expected.getCause().getMessage());
                }
                assertEquals("JobGate run must exit cleanly even when listener throws for " + dispInternal,
                        0, JobGate.activeRunCount());
                JobGate.close();
                shouldThrow.set(false);

                // (c) Inside a tracked HTTP request -> zero latch, zero contamination!
                KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
                RequestGate.open("req-" + dispInternal, null);
                JobGate.open();
                Object reqToken = RequestGate.enter();
                try {
                    seenActiveJob.set(false);
                    dispatchMethod.invoke(null, invokeArgs);
                    assertFalse("in-request listener must not enter JobGate for " + dispInternal, seenActiveJob.get());
                    assertFalse("in-request listener must not latch for " + dispInternal,
                            KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
                } finally {
                    RequestGate.exit(reqToken);
                }
                assertTrue("in-request listener must not contaminate window for " + dispInternal,
                        JobGate.close().isEmpty());
            }

            // Fail-closed 1: primary class with zero matching invokeinterface sites -> asyncHookFailed=true.
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            byte[] emptyPrimary = generateEmptyClass("org/apache/catalina/session/StandardSession");
            assertNull(transformer.transform(SessionListenerHookTest.class.getClassLoader(),
                    "org/apache/catalina/session/StandardSession", null,
                    SessionListenerHookTest.class.getProtectionDomain(), emptyPrimary));
            assertTrue("primary session-listener class missing call sites must fail closed",
                    ServerEntries.hadAsyncHookFailure());

            // Non-primary inner class with zero matching invokeinterface sites -> no failure.
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            byte[] emptyInner = generateEmptyClass("org/eclipse/jetty/server/session/SessionHandler$1");
            assertNull(transformer.transform(SessionListenerHookTest.class.getClassLoader(),
                    "org/eclipse/jetty/server/session/SessionHandler$1", null,
                    SessionListenerHookTest.class.getProtectionDomain(), emptyInner));
            assertFalse("non-primary inner class without listener call sites must not fail closed",
                    ServerEntries.hadAsyncHookFailure());

            // Fail-closed 2: inaccessible classloader (parent=null) -> asyncHookFailed=true.
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ClassLoader isolatedLoader = new ClassLoader(null) { };
            byte[] validDisp = generateSyntheticDispatcher("org/apache/catalina/session/StandardSession",
                    "javax/servlet/http/HttpSessionListener", "sessionDestroyed",
                    "(Ljavax/servlet/http/HttpSessionEvent;)V", 1);
            assertNull(transformer.transform(isolatedLoader,
                    "org/apache/catalina/session/StandardSession", null, null, validDisp));
            assertTrue("inaccessible loader for session-listener class must fail closed",
                    ServerEntries.hadAsyncHookFailure());
        } finally {
            RequestGate.disarm();
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            ServerEntries.restoreUnhookedAsyncDispatchers(savedUnhooked);
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(savedLatch);
        }
    }

    @Test
    public void jettyNestedSessionHandlerFailsClosedOnlyWhenItsCoreSessionManagerLacksCallSites() throws Exception {
        // Jetty 12's ee8/ee9 nested SessionHandler has no listener call site of its own (its
        // nested CoreSessionManager dispatches): loading it must neither change it nor declare
        // a hook failure, while a CoreSessionManager without call sites still fails closed.
        final ServerEntries transformer = new ServerEntries(true);
        ClassLoader loader = SessionListenerHookTest.class.getClassLoader();
        java.security.ProtectionDomain pd = SessionListenerHookTest.class.getProtectionDomain();
        try {
            for (String ee : new String[] {"ee8", "ee9"}) {
                String outer = "org/eclipse/jetty/" + ee + "/nested/SessionHandler";
                String core = outer + "$CoreSessionManager";

                ServerEntries.setHookStatusForTests(false, false, false, false, false);
                assertNull(transformer.transform(loader, outer, null, pd, generateEmptyClass(outer)));
                assertFalse(outer + " without call sites of its own must not declare a hook failure",
                        ServerEntries.hadAsyncHookFailure());

                ServerEntries.setHookStatusForTests(false, false, false, false, false);
                assertNull(transformer.transform(loader, core, null, pd, generateEmptyClass(core)));
                assertTrue(core + " without call sites must fail closed", ServerEntries.hadAsyncHookFailure());

                ServerEntries.setHookStatusForTests(false, false, false, false, false);
                byte[] wrapped = transformer.transform(loader, core, null, pd, generateSyntheticDispatcher(core,
                        "jakarta/servlet/http/HttpSessionListener", "sessionDestroyed",
                        "(Ljakarta/servlet/http/HttpSessionEvent;)V", 1));
                assertNotNull(core + " call sites must be rewritten", wrapped);
                assertTrue(ServerEntries.carriesSessionListenerChange(wrapped));
                assertFalse(ServerEntries.hadAsyncHookFailure());
            }
        } finally {
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
        }
    }

    @Test
    public void asmBridgePropagatesContainerNativeFlagAndLoadTimeCarriesCheckIsIdempotent() throws Exception {
        boolean savedLatch = KeployDedupAgent.observedPreCapturedUntrackedExecutor.get();
        try {
            // 1. Verify the ASM-emitted bridge passes containerNative=true for container-native
            //    listener interfaces (skipping exact SessionListenerBridge) and containerNative=false
            //    for Servlet listener interfaces (NEVER skipping SessionListenerBridge).
            final ServerEntries transformer = new ServerEntries(true);
            ClassLoader pdLoader = SessionListenerHookTest.class.getClassLoader();
            java.security.ProtectionDomain pd = SessionListenerHookTest.class.getProtectionDomain();

            final String nativeDisp = "io/undertow/server/session/SessionListeners";
            final String nativeIface = "io/undertow/server/session/SessionListener";
            final String nativeDesc =
                    "(Lio/undertow/server/session/Session;Lio/undertow/server/HttpServerExchange;"
                    + "Lio/undertow/server/session/SessionListener$SessionDestroyedReason;)V";
            final String servletDisp = "io/undertow/servlet/core/ApplicationListeners";
            final String servletIface = "jakarta/servlet/http/HttpSessionListener";
            final String servletDesc = "(Ljakarta/servlet/http/HttpSessionEvent;)V";

            final byte[] nativeIfaceBytes = generateSyntheticInterface(nativeIface, "sessionDestroyed", nativeDesc);
            final byte[] servletIfaceBytes = generateSyntheticInterface(servletIface, "sessionDestroyed", servletDesc);
            final byte[] nativeRaw = generateSyntheticDispatcher(nativeDisp, nativeIface, "sessionDestroyed",
                    nativeDesc, 3);
            final byte[] servletRaw = generateSyntheticDispatcher(servletDisp, servletIface, "sessionDestroyed",
                    servletDesc, 1);

            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            final byte[] nativeWrapped = transformer.transform(pdLoader, nativeDisp, null, pd, nativeRaw);
            final byte[] servletWrapped = transformer.transform(pdLoader, servletDisp, null, pd, servletRaw);
            assertNotNull("native dispatcher must be rewritten", nativeWrapped);
            assertNotNull("servlet dispatcher must be rewritten", servletWrapped);
            assertFalse("no hook failure expected", ServerEntries.hadAsyncHookFailure());

            // 2. Verify initial load (classBeingRedefined == null) on ALREADY-WRAPPED bytes is a
            //    no-op (returns null without double-wrapping) AND records sessionListenerHooked so a
            //    subsequent retransform with raw bytes re-applies the hook.
            final ServerEntries freshTransformer = new ServerEntries(true);
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            assertNull("load-time transform of already-wrapped class must return null (no double-wrap)",
                    freshTransformer.transform(pdLoader, servletDisp, null, pd, servletWrapped));
            assertFalse("load-time already-wrapped class must not fail hook",
                    ServerEntries.hadAsyncHookFailure());
            byte[] rehookedAfterLoad = freshTransformer.transform(pdLoader, servletDisp, Object.class, pd, servletRaw);
            assertNotNull("retransform of stripped class after load-time already-wrapped must re-apply hook",
                    rehookedAfterLoad);
            assertTrue(ServerEntries.carriesSessionListenerChange(rehookedAfterLoad));

            // Define a concrete class named io/undertow/servlet/core/SessionListenerBridge implementing
            // both synthetic interfaces and run it through BOTH ASM-rewritten dispatchers.
            final byte[] bridgeImplBytes = generateDualListenerImpl(
                    "io/undertow/servlet/core/SessionListenerBridge",
                    nativeIface, "sessionDestroyed", nativeDesc,
                    servletIface, "sessionDestroyed", servletDesc);

            ClassLoader execLoader = new ClassLoader(pdLoader) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    String internal = name.replace('.', '/');
                    byte[] raw = null;
                    if (nativeIface.equals(internal)) {
                        raw = nativeIfaceBytes;
                    } else if (servletIface.equals(internal)) {
                        raw = servletIfaceBytes;
                    } else if (nativeDisp.equals(internal)) {
                        raw = nativeWrapped;
                    } else if (servletDisp.equals(internal)) {
                        raw = servletWrapped;
                    } else if ("io/undertow/servlet/core/SessionListenerBridge".equals(internal)) {
                        raw = bridgeImplBytes;
                    } else if ("io/undertow/server/session/Session".equals(internal)
                            || "io/undertow/server/HttpServerExchange".equals(internal)
                            || "io/undertow/server/session/SessionListener$SessionDestroyedReason".equals(internal)
                            || "jakarta/servlet/http/HttpSessionEvent".equals(internal)) {
                        raw = generateEmptyClass(internal);
                    }
                    if (raw != null) {
                        Class<?> existing = findLoadedClass(name);
                        if (existing != null) {
                            return existing;
                        }
                        Class<?> defined = defineClass(name, raw, 0, raw.length);
                        if (resolve) {
                            resolveClass(defined);
                        }
                        return defined;
                    }
                    return super.loadClass(name, resolve);
                }
            };

            Object bridgeInstance = execLoader.loadClass("io.undertow.servlet.core.SessionListenerBridge")
                    .getDeclaredConstructor().newInstance();
            Class<?> nativeDispCls = execLoader.loadClass(nativeDisp.replace('/', '.'));
            Class<?> nativeIfaceCls = execLoader.loadClass(nativeIface.replace('/', '.'));
            Class<?> sessionCls = execLoader.loadClass("io.undertow.server.session.Session");
            Class<?> exchangeCls = execLoader.loadClass("io.undertow.server.HttpServerExchange");
            Class<?> reasonCls = execLoader.loadClass(
                    "io.undertow.server.session.SessionListener$SessionDestroyedReason");
            Method nativeDispatch = nativeDispCls.getMethod("dispatch",
                    nativeIfaceCls, sessionCls, exchangeCls, reasonCls);

            Class<?> servletDispCls = execLoader.loadClass(servletDisp.replace('/', '.'));
            Class<?> servletIfaceCls = execLoader.loadClass(servletIface.replace('/', '.'));
            Class<?> eventCls = execLoader.loadClass("jakarta.servlet.http.HttpSessionEvent");
            Method servletDispatch = servletDispCls.getMethod("dispatch", servletIfaceCls, eventCls);

            // (a) Container-native ASM bridge MUST pass containerNative=true -> skip SessionListenerBridge!
            RequestGate.disarm();
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            RequestGate.open("asm-native-bridge", null);
            JobGate.open();
            nativeDispatch.invoke(null, bridgeInstance, null, null, null);
            assertFalse("ASM container-native bridge must pass containerNative=true (must not latch on SessionListenerBridge)",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            assertTrue("ASM container-native bridge must not contaminate on SessionListenerBridge",
                    JobGate.close().isEmpty());

            // (b) Servlet ASM bridge MUST pass containerNative=false -> NEVER skip SessionListenerBridge!
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(false);
            RequestGate.open("asm-servlet-bridge", null);
            JobGate.open();
            servletDispatch.invoke(null, bridgeInstance, null);
            assertTrue("ASM servlet bridge must pass containerNative=false (must latch even for SessionListenerBridge)",
                    KeployDedupAgent.observedPreCapturedUntrackedExecutor.get());
            List<String> servletContam = JobGate.close();
            assertFalse("ASM servlet bridge must contaminate window", servletContam.isEmpty());
        } finally {
            RequestGate.disarm();
            ServerEntries.setHookStatusForTests(false, false, false, false, false);
            KeployDedupAgent.observedPreCapturedUntrackedExecutor.set(savedLatch);
        }
    }

    @Test(timeout = 180000)
    public void forkedTomcatAndJettyAndUndertowBackgroundSessionExpiryContaminatesAndLatches() throws Exception {
        for (String server : new String[] {"tomcat", "jetty", "undertow"}) {
            for (boolean prefixMode : new boolean[] {false, true}) {
                String label = server + " (prefix=" + prefixMode + ")";

                // 1. Background session expiry WITH app listeners -> W2 contaminated ("session-listener:") + latch!
                try (ForkedApp app = startSessionFork(server, "listeners", prefixMode)) {
                    String warm = app.runHttpTest("se/" + server + "-warm", "/clean");
                    assertFalse(label + " warm must not carry session-listener: " + warm,
                            warm.contains("session-listener:"));
                    if (!"undertow".equals(server)) {
                        assertFalse(label + " warm must not be contaminated: " + warm, warm.contains("contaminated"));
                        assertTrue(label + " baseline must keep asyncExecutors=true: " + app.lastHello,
                                parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    }
                    String cov1 = app.runHttpTest("se/" + server + "-create", "/create-session?ttl=1&bind=true");
                    assertFalse(label + " /create-session must not contaminate with session-listener: " + cov1,
                            cov1.contains("session-listener:"));

                    // W2 waits for the container's 1s background timer to fire sessionDestroyed during W2.
                    String cov2 = app.runHttpTest("se/" + server + "-expire", "/sleep?ms=8000&waitExpiry=true");
                    String counts = httpGet(app.port, "/counts");
                    assertFalse(label + " listener must actually have fired (counts=" + counts + ")",
                            counts.startsWith("0,"));
                    assertTrue(label + " W2 overlapping background session expiry MUST carry session-listener: "
                            + cov2 + "\nlog:\n" + readFile(app.log),
                            cov2.contains("session-listener:"));
                    assertFalse(label + " background session expiry MUST latch asyncExecutors=false: " + app.lastHello,
                            parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                }

                // 1b. Background session expiry with ONLY HttpSessionBindingListener (no HttpSessionListener) ->
                //     W2 contaminated ("session-listener:...#valueUnbound") + latched!
                if (!"undertow".equals(server)) {
                    try (ForkedApp app = startSessionFork(server, "none", prefixMode)) {
                        app.runHttpTest("se/" + server + "-bind-create", "/create-session?ttl=1&bind=true");
                        String cov2 = app.runHttpTest("se/" + server + "-bind-expire",
                                "/sleep?ms=8000&waitExpiry=true");
                        assertTrue(label + " W2 overlapping HttpSessionBindingListener.valueUnbound MUST carry"
                                + " session-listener: " + cov2 + "\nlog:\n" + readFile(app.log),
                                cov2.contains("session-listener:") && cov2.contains("#valueUnbound"));
                        assertFalse(label + " background valueUnbound MUST latch asyncExecutors=false: "
                                + app.lastHello,
                                parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    }
                }

                // 2. Synchronous in-request session.invalidate() WITH listeners -> ZERO session-listener contamination!
                try (ForkedApp app = startSessionFork(server, "listeners", prefixMode)) {
                    String cov1 = app.runHttpTest("se/" + server + "-sync-inv", "/invalidate-sync");
                    assertFalse(label + " synchronous in-request invalidate must not carry session-listener: " + cov1,
                            cov1.contains("session-listener:"));
                    if (!"undertow".equals(server)) {
                        assertFalse(label + " synchronous in-request invalidate must not be contaminated: " + cov1,
                                cov1.contains("contaminated"));
                        assertTrue(label + " synchronous in-request invalidate must keep asyncExecutors=true: "
                                + app.lastHello + "\nlog:\n" + readFile(app.log),
                                parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    }
                }

                // 3. Background session expiry with NO app listeners on Tomcat & Jetty -> ZERO false latch!
                if (!"undertow".equals(server)) {
                    try (ForkedApp app = startSessionFork(server, "none", prefixMode)) {
                        app.runHttpTest("se/" + server + "-nolistener-create", "/create-session?ttl=1&bind=false");
                        String cov2 = app.runHttpTest("se/" + server + "-nolistener-wait", "/sleep?ms=2400");
                        assertFalse(label + " listener-free background expiry must not contaminate W2: " + cov2
                                + "\nlog:\n" + readFile(app.log),
                                cov2.contains("contaminated"));
                        assertTrue(label + " listener-free background expiry must keep asyncExecutors=true: "
                                + app.lastHello + "\nlog:\n" + readFile(app.log),
                                parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    }
                }
            }
        }
    }

    private ForkedApp startSessionFork(String server, String listenerMode, boolean externalJacocoPrefixMode)
            throws Exception {
        ServerSocket collector = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        collector.setSoTimeout(60000);
        List<String> cmd = new ArrayList<>();
        cmd.add(new File(System.getProperty("java.home"), "bin/java").getPath());
        cmd.add("-Djava.io.tmpdir=" + tmp.newFolder().getPath());
        if (externalJacocoPrefixMode) {
            File jacocoJar = tmp.newFile("jacocoagent-sess-" + System.nanoTime() + ".jar");
            AgentJar.extractTo(jacocoJar);
            cmd.add("-javaagent:" + jacocoJar.getPath() + "=includes=org.example.*,output=none");
        }
        cmd.add("-javaagent:" + sdkJar().getPath());
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add(SessionExpiryApp.class.getName());
        cmd.add(server);
        cmd.add(listenerMode);

        File log = tmp.newFile("fork-sess-" + server + "-" + listenerMode + "-" + System.nanoTime() + ".log");
        ProcessBuilder pb = new ProcessBuilder(cmd)
                .directory(tmp.newFolder())
                .redirectErrorStream(true)
                .redirectOutput(log);
        Map<String, String> env = pb.environment();
        env.keySet().removeIf(k -> k.startsWith("KEPLOY_") || k.equals("JAVA_TOOL_OPTIONS")
                || k.equals("JDK_JAVA_OPTIONS") || k.equals("_JAVA_OPTIONS"));
        if (!externalJacocoPrefixMode) {
            File testClasses = new File(SessionExpiryApp.class.getProtectionDomain().getCodeSource()
                    .getLocation().toURI());
            env.put("KEPLOY_JAVA_CLASS_DIRS", testClasses.getAbsolutePath());
        }
        env.put("KEPLOY_COVERAGE_ENDPOINT", "127.0.0.1:" + collector.getLocalPort());
        env.put("KEPLOY_JAVA_DEDUP_WARMUP_DISABLED", "true");
        env.put("KEPLOY_JAVA_END_WAIT_MS", "2000");
        env.put("KEPLOY_DEDUP_POD_UID", "pod-uid-sess");
        env.put("KEPLOY_DEDUP_POD_NAME", "pod-name-sess");
        env.put("KEPLOY_DEDUP_SESSION_ID", "session-sess");

        Process proc = pb.start();
        try {
            int port = waitForPort(log, proc);
            Socket sdk = collector.accept();
            sdk.setSoTimeout(60000);
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(sdk.getInputStream(), StandardCharsets.UTF_8));
            OutputStream out = sdk.getOutputStream();
            String hello = in.readLine();
            return new ForkedApp(proc, log, collector, sdk, in, out, port, hello);
        } catch (Throwable t) {
            proc.destroyForcibly();
            collector.close();
            throw t;
        }
    }

    private File sdkJar() throws IOException {
        File jar = tmp.newFile("keploy-sdk-sess-" + System.nanoTime() + ".jar");
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", KeployDedupAgent.class.getName());
        manifest.getMainAttributes().putValue("Can-Retransform-Classes", "true");
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar), manifest)) {
            out.putNextEntry(new ZipEntry("META-INF/keploy-test"));
            out.closeEntry();
        }
        return jar;
    }

    private static byte[] generateEmptyClass(String internalName) {
        return generateEmptySubclass(internalName, "java/lang/Object");
    }

    private static byte[] generateEmptySubclass(String internalName, String superInternal) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, superInternal, null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, superInternal, "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateDualListenerImpl(String internalName,
            String iface1, String method1, String desc1,
            String iface2, String method2, String desc2) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object",
                new String[] {iface1, iface2});
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        MethodVisitor m1 = cw.visitMethod(Opcodes.ACC_PUBLIC, method1, desc1, null, null);
        m1.visitCode();
        m1.visitInsn(Opcodes.RETURN);
        m1.visitMaxs(0, 0);
        m1.visitEnd();
        MethodVisitor m2 = cw.visitMethod(Opcodes.ACC_PUBLIC, method2, desc2, null, null);
        m2.visitCode();
        m2.visitInsn(Opcodes.RETURN);
        m2.visitMaxs(0, 0);
        m2.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateSyntheticInterface(String internalName, String methodName, String desc) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE,
                internalName, null, "java/lang/Object", null);
        cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, methodName, desc, null, null).visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateSyntheticDispatcher(String internalName, String ifaceInternal, String methodName,
            String methodDesc, int argc) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        String staticDesc = "(L" + ifaceInternal + ";" + methodDesc.substring(1);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "dispatch", staticDesc, null, null);
        mv.visitCode();
        for (int i = 0; i <= argc; i++) {
            mv.visitVarInsn(Opcodes.ALOAD, i);
        }
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, ifaceInternal, methodName, methodDesc, true);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static JsonObject parseHello(String helloLine) {
        assertNotNull("HELLO line must not be null", helloLine);
        assertTrue("expected HELLO prefix, got: " + helloLine, helloLine.startsWith("HELLO "));
        return JsonParser.parseString(helloLine.substring("HELLO ".length())).getAsJsonObject();
    }

    private static int waitForPort(File log, Process proc) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            for (String line : Files.readAllLines(log.toPath(), StandardCharsets.UTF_8)) {
                if (line.startsWith("PORT ")) {
                    return Integer.parseInt(line.substring("PORT ".length()).trim());
                }
            }
            assertTrue("forked JVM exited early:\n" + readFile(log), proc.isAlive());
            Thread.sleep(50);
        }
        throw new AssertionError("timed out waiting for PORT:\n" + readFile(log));
    }

    private static String readFile(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static String httpGet(int port, String path) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(30000);
            socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            InputStream in = socket.getInputStream();
            String status = readHttpLine(in);
            assertTrue("expected HTTP 200 for " + path + ", got: " + status, status.contains(" 200 "));
            int length = -1;
            String header;
            while (!(header = readHttpLine(in)).isEmpty()) {
                if (header.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                    length = Integer.parseInt(header.substring("content-length:".length()).trim());
                }
            }
            if (length >= 0) {
                byte[] body = new byte[length];
                int read = 0;
                while (read < length) {
                    int n = in.read(body, read, length - read);
                    assertTrue(n > 0);
                    read += n;
                }
                return new String(body, StandardCharsets.UTF_8);
            }
            ByteArrayOutputStream rest = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            for (int n; (n = in.read(buf)) > 0; ) {
                rest.write(buf, 0, n);
            }
            return new String(rest.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String readHttpLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) >= 0 && b != '\n') {
            if (b != '\r') {
                line.write(b);
            }
        }
        return new String(line.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static final class ForkedApp implements Closeable {
        final Process proc;
        final File log;
        final ServerSocket collector;
        final Socket sdk;
        final BufferedReader in;
        final OutputStream out;
        final int port;
        String lastHello;

        ForkedApp(Process proc, File log, ServerSocket collector, Socket sdk, BufferedReader in,
                OutputStream out, int port, String hello) {
            this.proc = proc;
            this.log = log;
            this.collector = collector;
            this.sdk = sdk;
            this.in = in;
            this.out = out;
            this.port = port;
            this.lastHello = hello;
        }

        void send(String cmd) throws IOException {
            out.write((cmd + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        String nextNonHello() throws IOException {
            while (true) {
                String line = in.readLine();
                if (line == null) {
                    throw new IOException("EOF from agent; log:\n" + readFile(log));
                }
                if (line.startsWith("HELLO ")) {
                    this.lastHello = line;
                    continue;
                }
                return line;
            }
        }

        String runHttpTest(String testId, String path) throws IOException {
            send("START " + testId);
            assertEquals("ACK", nextNonHello());
            assertEquals("ok", httpGet(port, path));
            send("END " + testId);
            String cov = nextNonHello();
            assertTrue("expected COV, got: " + cov, cov != null && cov.startsWith("COV "));
            String line;
            while (!(line = nextNonHello()).equals("ACK")) {
                assertTrue(line, line.startsWith("CLASSES ") || line.startsWith("MANIFEST "));
            }
            return cov.substring("COV ".length());
        }

        @Override
        public void close() throws IOException {
            try {
                sdk.close();
            } catch (IOException ignored) {
            }
            try {
                collector.close();
            } catch (IOException ignored) {
            }
            proc.destroy();
            try {
                if (!proc.waitFor(5, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                }
            } catch (InterruptedException e) {
                proc.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
    }
}

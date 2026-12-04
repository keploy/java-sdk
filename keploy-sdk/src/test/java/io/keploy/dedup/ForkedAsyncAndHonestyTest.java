package io.keploy.dedup;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import org.example.servers.AsyncHonestyApp;
import org.example.servers.AsyncTail;
import org.example.servers.Tail;
import org.jacoco.agent.AgentJar;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * End-to-end forked {@code -javaagent} JVM tests verifying v3 protocol honesty across both
 * embedded-JaCoCo index mode AND external-JaCoCo {@code appPackagePrefix} k8s
 * mode, plain JDK executors, {@code CompletableFuture} dependent stages,
 * fail-closed unknown executors, {@code KEPLOY_JAVA_ASYNC_CALLSITES=off},
 * whole-jar fallback, Jetty cold-start, uncounted server
 * {@code no-server-entry}, and Kafka listener attribution in TCP {@code COV}.
 */
public class ForkedAsyncAndHonestyTest {

    private static final String ASYNC_TAIL = AsyncTail.class.getName().replace('.', '/');

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test(timeout = 120000)
    public void forkedIndexModePlainExecutorTailCausesWindowCutAndTailContaminationUntilDrained() throws Exception {
        try (ForkedApp app = startFork("tomcat", "80", false, false, null, null)) {
            JsonObject hello = parseHello(app.initialHello);
            assertEquals(3, hello.get("proto").getAsInt());
            assertTrue("windowCut true", hello.get("windowCut").getAsBoolean());
            assertTrue("asyncExecutors true in index mode", hello.get("asyncExecutors").getAsBoolean());
            assertEquals("pod-uid-1", hello.get("podUid").getAsString());
            assertEquals("pod-name-1", hello.get("podName").getAsString());
            assertEquals("session-1", hello.get("sessionId").getAsString());
            assertFalse("jvmNonce non-empty", hello.get("jvmNonce").getAsString().isEmpty());
            assertFalse("buildId non-empty", hello.get("buildId").getAsString().isEmpty());

            // Test 1: submits a 450ms task to plain Executors.newFixedThreadPool with endWait=80ms -> windowCut:true!
            String cov1 = app.runHttpTest("ts/t1", "/submit-tail?ms=450");
            assertTrue("Test 1 must be windowCut: " + cov1, cov1.contains("\"windowCut\":true"));

            // Test 2 starts IMMEDIATELY while Test 1's 450ms task is STILL executing -> contaminated: ["tail:ts/t1"]!
            String cov2 = app.runHttpTest("ts/t2", "/clean");
            assertTrue("Test 2 must carry tail contamination from cut Test 1: " + cov2,
                    cov2.contains("\"contaminated\":[\"tail:ts/t1\"]"));

            // Wait for Test 1's 450ms task to drain completely -> Test 3 must be clean!
            Thread.sleep(600);
            String cov3 = app.runHttpTest("ts/t3", "/clean");
            assertFalse("Test 3 after drain must not be windowCut: " + cov3, cov3.contains("windowCut"));
            assertFalse("Test 3 after drain must not be contaminated: " + cov3, cov3.contains("contaminated"));
        }
    }

    @Test(timeout = 120000)
    public void forkedExternalJacocoPrefixModeTracksCompletableFutureDependentsAndChainedAsync() throws Exception {
        // Exact k8s mode: -javaagent:jacocoagent.jar FIRST, -javaagent:keploy-sdk.jar SECOND,
        // NO KEPLOY_JAVA_CLASS_DIRS -> premain derives appPackagePrefix ("org/example/servers/")!
        try (ForkedApp app = startFork("tomcat", "80", true, false, null, null)) {
            JsonObject hello = parseHello(app.initialHello);
            assertTrue("k8s external-JaCoCo prefix mode must declare windowCut=true",
                    hello.get("windowCut").getAsBoolean());
            assertTrue("k8s external-JaCoCo prefix mode must declare asyncExecutors=true",
                    hello.get("asyncExecutors").getAsBoolean());

            // 1. Fast supplier with slow synchronous dependent: supplyAsync(latch-gated, pool).thenAccept(350ms audit)
            //    with endWait=80ms -> MUST report windowCut:true while audit runs!
            String cov1 = app.runHttpTest("ts/cf-dep", "/cf-then-accept?ms=350");
            assertTrue("CF dependent thenAccept(audit) must keep window open and trigger windowCut: " + cov1,
                    cov1.contains("\"windowCut\":true"));

            // Wait for audit to finish, then verify tail contamination was observed and drains.
            Thread.sleep(500);
            String covDrain = app.runHttpTest("ts/drain-after-cf", "/clean");
            assertTrue("window after cut CF dependent must report tail:ts/cf-dep: " + covDrain,
                    covDrain.contains("\"contaminated\":[\"tail:ts/cf-dep\"]"));

            // 2. Chained thenApplyAsync(350ms, pool) with endWait=80ms -> MUST report windowCut:true!
            String cov2 = app.runHttpTest("ts/cf-chain", "/cf-then-apply-async?ms=350");
            assertTrue("CF thenApplyAsync must keep window open and trigger windowCut: " + cov2,
                    cov2.contains("\"windowCut\":true"));
            Thread.sleep(500);
        }

        // Also verify with long endWait (2000ms) that the dependent audit's AsyncTail probe lands INSIDE Test 1's COV!
        try (ForkedApp app = startFork("tomcat", "2000", true, false, null, null)) {
            String cov = app.runHttpTest("ts/cf-dep-captured", "/cf-then-accept?ms=250");
            assertFalse("sufficient wait must not cut: " + cov, cov.contains("windowCut"));
            assertTrue("dependent audit's AsyncTail probe must land in COV: " + cov,
                    cov.contains("\"" + ASYNC_TAIL + "\""));
        }
    }

    @Test(timeout = 120000)
    public void forkedUnknownSerializableExecutorIsUnwrappedAndContaminatesCurrentAndNextWindow() throws Exception {
        try (ForkedApp app = startFork("tomcat", "2000", false, false, null, null)) {
            // 1. Synchronous SerializableOnlyExecutor throws IllegalStateException if task is wrapped.
            String cov = app.runHttpTest("ts/unknown-exec", "/unknown-serializable");
            assertFalse("must not fail or cut: " + cov, cov.contains("windowCut"));
            assertTrue("unknown executor must contaminate COV with untracked-executor: " + cov,
                    cov.contains("\"contaminated\":[\"untracked-executor:"
                            + AsyncHonestyApp.SerializableOnlyExecutor.class.getName() + "\"]"));

            // 2. Async 350ms task on unknown SerializableOnlyExecutor -> Test 1 gets
            //    untracked-executor:... AND Test 2 immediately gets tail:ts/unknown-async!
            String covAsync = app.runHttpTest("ts/unknown-async", "/unknown-serializable-async?ms=350");
            assertTrue("Test 1 must carry untracked-executor: " + covAsync,
                    covAsync.contains("untracked-executor:"
                            + AsyncHonestyApp.SerializableOnlyExecutor.class.getName()));
            String covNext = app.runHttpTest("ts/after-unknown", "/clean");
            assertTrue("Test 2 immediately after untracked async hand-off must carry tail contamination: " + covNext,
                    covNext.contains("\"tail:ts/unknown-async\""));
            Thread.sleep(450);
        }
    }

    @Test(timeout = 120000)
    public void forkedExternalCfDependentAndConcreteAsyncFormsAreTrackedOrFlagged() throws Exception {
        try (ForkedApp app = startFork("tomcat", "80", false, false, null, null)) {
            // External library CompletableFuture.thenAccept(350ms audit) with endWait=80ms -> windowCut:true!
            String covExtCut = app.runHttpTest("ts/ext-cf-cut", "/external-cf-dependent?ms=350");
            assertTrue("external CF plain thenAccept must hold window permit and cut at 80ms: " + covExtCut,
                    covExtCut.contains("\"windowCut\":true"));
            Thread.sleep(450);
            String covAfterExt = app.runHttpTest("ts/after-ext-cf", "/clean");
            assertTrue("window after cut external CF must carry tail:ts/ext-cf-cut: " + covAfterExt,
                    covAfterExt.contains("\"tail:ts/ext-cf-cut\""));

            // CompletionStage-typed thenApplyAsync(350ms) with endWait=80ms -> windowCut:true!
            String covStage = app.runHttpTest("ts/stage-async", "/completion-stage-async?ms=350");
            assertTrue("CompletionStage.thenApplyAsync must hold window permit and cut at 80ms: " + covStage,
                    covStage.contains("\"windowCut\":true"));
            Thread.sleep(450);
            app.runHttpTest("ts/after-stage", "/clean");
        }

        // With 2000ms endWait: external CF dependent's AsyncTail probe lands cleanly inside COV,
        // and concrete custom pool / Thread subclass / ForkJoinTask.fork / CompletionService / method-ref all flag!
        try (ForkedApp app = startFork("tomcat", "2000", false, false, null, null)) {
            String covExt = app.runHttpTest("ts/ext-cf-ok", "/external-cf-dependent?ms=200");
            assertFalse("external CF with sufficient wait must not cut: " + covExt, covExt.contains("windowCut"));
            assertTrue("unallowlisted external library thread start must be flagged by JDK sink: " + covExt,
                    covExt.contains("untracked-sink:thread-start:io.fakeexternal.FakeExternalHttpClient"));
            assertTrue("external CF audit probe must land in COV: " + covExt,
                    covExt.contains("\"" + ASYNC_TAIL + "\""));

            String covConcrete = app.runHttpTest("ts/concrete-pool", "/concrete-pool");
            assertTrue("concrete ThreadPoolExecutor subclass must contaminate: " + covConcrete,
                    covConcrete.contains("untracked-executor:" + AsyncHonestyApp.ConcreteCustomPool.class.getName()));

            String covSubThread = app.runHttpTest("ts/sub-thread", "/subclassed-thread");
            assertTrue("subclassed Thread.start() must contaminate: " + covSubThread,
                    covSubThread.contains("\"untracked-async:thread-start\""));

            String covFork = app.runHttpTest("ts/fj-fork", "/fork-join-fork");
            assertTrue("ForkJoinTask.fork() must contaminate: " + covFork,
                    covFork.contains("\"untracked-async:fork\""));

            String covEcs = app.runHttpTest("ts/ecs-submit", "/completion-service");
            assertTrue("ExecutorCompletionService.submit() must contaminate: " + covEcs,
                    covEcs.contains("untracked-executor:java.util.concurrent.ExecutorCompletionService"));

            String covMethodRef = app.runHttpTest("ts/method-ref", "/method-ref");
            assertTrue("executor::execute method ref must contaminate: " + covMethodRef,
                    covMethodRef.contains("untracked-executor:java.util.concurrent.ThreadPoolExecutor"));
        }
    }

    @Test(timeout = 120000)
    public void forkedUntrackedScheduleAndThreadStartContaminateCov() throws Exception {
        try (ForkedApp app = startFork("tomcat", "2000", false, false, null, null)) {
            String covSched = app.runHttpTest("ts/sched", "/untracked-schedule");
            assertTrue("ScheduledExecutorService.schedule must contaminate COV: " + covSched,
                    covSched.contains("\"untracked-async:schedule\""));

            String covThread = app.runHttpTest("ts/thread", "/untracked-thread");
            assertTrue("Thread.start() must contaminate COV: " + covThread,
                    covThread.contains("\"untracked-async:thread-start\""));
        }
    }

    @Test(timeout = 120000)
    public void forkedAsyncCallSitesOffSwitchLeavesTasksUnwrappedAndDeclaresAsyncExecutorsFalse() throws Exception {
        try (ForkedApp app = startFork("tomcat", "80", false, true, null, null)) {
            JsonObject hello = parseHello(app.initialHello);
            assertTrue("windowCut still true for Tomcat", hello.get("windowCut").getAsBoolean());
            assertFalse("KEPLOY_JAVA_ASYNC_CALLSITES=off must declare asyncExecutors=false",
                    hello.get("asyncExecutors").getAsBoolean());

            // Plain ExecutorService.submit is NOT rewritten when KEPLOY_JAVA_ASYNC_CALLSITES=off.
            String cov = app.runHttpTest("ts/off", "/submit-tail?ms=350");
            assertFalse("plain executor must NOT be wrapped when callsites=off: " + cov,
                    cov.contains("windowCut"));
            Thread.sleep(450);
        }
    }

    @Test(timeout = 120000)
    public void forkedWholeJarFallbackDeclaresAsyncExecutorsFalse() throws Exception {
        // Build an executable jar that carries foreign META-INF/maven metadata and no
        // package root for a known launcher (forces IndexReport.SOURCE_WHOLE_JAR, appOnly=false).
        File wholeJar = tmp.newFile("whole-jar-" + System.nanoTime() + ".jar");
        Manifest mf = new Manifest();
        mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        mf.getMainAttributes().put(Attributes.Name.MAIN_CLASS, AsyncHonestyApp.class.getName());
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(wholeJar), mf)) {
            // No classes under org/example/servers inside this jar -> AppClasses.derive finds 0
            // classes under root, falling back to whole-jar on a dummy class inside the jar.
            jos.putNextEntry(new ZipEntry("com/thirdparty/Dummy.class"));
            jos.write(new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0, 0, 52});
            jos.closeEntry();
            jos.putNextEntry(new ZipEntry("META-INF/maven/com.thirdparty/dummy1/pom.properties"));
            jos.write("groupId=com.thirdparty\nartifactId=dummy1\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new ZipEntry("META-INF/maven/org.other/dummy2/pom.properties"));
            jos.write("groupId=org.other\nartifactId=dummy2\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        try (ForkedApp app = startFork("whole-jar", "200", false, false, wholeJar, null)) {
            JsonObject hello = parseHello(app.initialHello);
            assertFalse("whole-jar fallback must declare asyncExecutors=false, got: " + app.initialHello,
                    hello.get("asyncExecutors").getAsBoolean());
            String log = readFile(app.log);
            assertTrue("positive control: whole-jar fallback logged: " + log,
                    log.contains("could not tell the app's own classes from its libraries"));
        }
    }

    @Test(timeout = 120000)
    public void forkedJettyColdStartDeclaresWindowCutTrueAndUncountedServerMarksNoServerEntry() throws Exception {
        String jettyNonce;
        // 1. Jetty cold-start: BEFORE any HTTP request is made, HELLO already declares windowCut=true!
        try (ForkedApp jetty = startFork("jetty", "2000", false, false, null, null)) {
            JsonObject hello = parseHello(jetty.initialHello);
            jettyNonce = hello.get("jvmNonce").getAsString();
            assertTrue("Jetty cold-start must declare windowCut=true before first request: " + jetty.initialHello,
                    hello.get("windowCut").getAsBoolean());
            String cov = jetty.runHttpTest("ts/jetty-1", "/clean");
            assertFalse("Jetty request is counted, no no-server-entry: " + cov, cov.contains("no-server-entry"));
        }

        // 2. Uncounted HTTP server (JDK HttpServer): sun/net/httpserver/ServerImpl is in UNCOUNTED
        //    (so HELLO reports windowCut=false once loaded) AND runtime probes with enteredCount == 0
        //    still fail closed with no-server-entry!
        try (ForkedApp uncounted = startFork("uncounted", "2000", false, false, null, null)) {
            JsonObject hello = parseHello(uncounted.initialHello);
            assertNotEquals("distinct JVM restart must generate a distinct jvmNonce",
                    jettyNonce, hello.get("jvmNonce").getAsString());
            String cov = uncounted.runHttpTest("ts/uncounted-1", "/clean");
            assertTrue("uncounted server recording probes must emit unverified no-server-entry: " + cov,
                    cov.contains("\"unverified\":[\"no-server-entry\"]"));
            assertFalse("uncounted server must NOT put no-server-entry in contaminated (enterprise compat): " + cov,
                    cov.contains("\"contaminated\""));
            assertNotNull("JDK HttpServer must refresh HELLO with windowCut=false", uncounted.lastHello);
            JsonObject latest = parseHello(uncounted.lastHello);
            assertFalse("JDK HttpServer must declare windowCut=false: " + uncounted.lastHello,
                    latest.get("windowCut").getAsBoolean());
            assertFalse("JDK HttpServer must declare asyncExecutors=false: " + uncounted.lastHello,
                    latest.get("asyncExecutors").getAsBoolean());
        }
    }

    @Test(timeout = 120000)
    public void forkedVirtualThreadStartAndBuilderFlagAndTrackLiveness() throws Exception {
        String spec = System.getProperty("java.specification.version");
        org.junit.Assume.assumeTrue("Virtual threads require JDK 21+",
                !spec.startsWith("1.") && Integer.parseInt(spec) >= 21);

        // External-JaCoCo prefix mode ("org/example/servers/") automatically rewrites
        // the dynamically defined org/example/servers/VirtualThreadHelper on load!
        // For each virtual-thread form:
        //   1. Start a latch-held virtual thread during window 1 (assert untracked-async:*).
        //   2. Immediately run a throwaway /clean window to CONSUME the one-time
        //      untrackedTailReportedOnce report.
        //   3. Sleep 2200ms (strictly past the default 2000ms untrackedTailWindowNanos)
        //      while the virtual thread remains blocked on the latch.
        //   4. Run /clean and assert tail:<window-1> — this CAN ONLY PASS if the
        //      post-call DUP + trackUntrackedThread tracked Thread.isAlive().
        //   5. Release the latch via /release-virtual and assert the next /clean is clean.
        try (ForkedApp app = startFork("tomcat", "2000", true, false, null, null)) {
            String covDirect = app.runHttpTest("ts/vthread-1", "/virtual-thread-latch");
            assertTrue("Thread.startVirtualThread must contaminate COV: " + covDirect,
                    covDirect.contains("\"untracked-async:virtual-thread\""));

            // Consume one-time report so the later assertion genuinely depends on Thread.isAlive().
            app.runHttpTest("ts/vthread-consume-once", "/clean");
            Thread.sleep(2200); // Strictly past default 2000ms base tail while virtual thread is held on latch!
            String covAfterDirect = app.runHttpTest("ts/vthread-still-alive", "/clean");
            assertTrue("window past 2s base tail & after one-time report while virtual thread is alive "
                    + "must carry tail: " + covAfterDirect,
                    covAfterDirect.contains("\"tail:ts/vthread-1\""));

            app.runHttpTest("ts/vthread-release", "/release-virtual");
            String covDirectDone = app.runHttpTest("ts/vthread-done", "/clean");
            assertFalse("window after virtual thread exits must be clean: " + covDirectDone,
                    covDirectDone.contains("\"tail:ts/vthread-1\""));

            String covBuilder = app.runHttpTest("ts/vbuilder-1", "/virtual-builder-latch");
            assertTrue("Thread.ofVirtual().start() must contaminate COV: " + covBuilder,
                    covBuilder.contains("\"untracked-async:thread-builder\""));

            // Consume one-time report so the later assertion genuinely depends on Thread.isAlive().
            app.runHttpTest("ts/vbuilder-consume-once", "/clean");
            Thread.sleep(2200); // Strictly past default 2000ms base tail while builder virtual thread is held on latch!
            String covAfterBuilder = app.runHttpTest("ts/vbuilder-still-alive", "/clean");
            assertTrue("window past 2s base tail & after one-time report while builder virtual thread is alive "
                    + "must carry tail: " + covAfterBuilder,
                    covAfterBuilder.contains("\"tail:ts/vbuilder-1\""));

            app.runHttpTest("ts/vbuilder-release", "/release-virtual");
            String covBuilderDone = app.runHttpTest("ts/vbuilder-done", "/clean");
            assertFalse("window after builder virtual thread exits must be clean: " + covBuilderDone,
                    covBuilderDone.contains("\"tail:ts/vbuilder-1\""));
        }
    }

    @Test(timeout = 120000)
    public void forkedPreCapturedAndLazyMethodRefsAndLibraryHandOffsDropAsyncExecutorsAcrossReconnect()
            throws Exception {
        // 1. Pre-captured field Consumer<Runnable> dispatch = pool::execute initialized at startup
        //    latches asyncExecutors=false in HELLO and stays false across TCP reconnect.
        try (ForkedApp app = startFork("precaptured-tomcat", "2000", false, false, null, null)) {
            // Trigger one START/END to ensure any startup-captured latch is reflected in HELLO.
            app.runHttpTest("ts/pre-1", "/clean");
            JsonObject latest = parseHello(app.lastHello);
            assertTrue("windowCut stays true on Tomcat", latest.get("windowCut").getAsBoolean());
            assertFalse("startup pre-captured pool::execute must latch asyncExecutors=false: " + app.lastHello,
                    latest.get("asyncExecutors").getAsBoolean());

            String reconnHello = app.reconnectAndReadHello();
            JsonObject reconn = parseHello(reconnHello);
            assertTrue("windowCut stays true across reconnect", reconn.get("windowCut").getAsBoolean());
            assertFalse("asyncExecutors=false must stay latched across reconnect: " + reconnHello,
                    reconn.get("asyncExecutors").getAsBoolean());
        }

        // 2. Lazy in-window capture (W1 captures pool::execute, W2 invokes cached ref) flips HELLO
        //    to asyncExecutors=false before W1's COV and stays false across W2 and reconnect.
        //    First assert Tomcat keeps asyncExecutors=true after a /clean window (proves Tomcat's
        //    own NIO2 connector never false-latches and the subsequent latch is real).
        try (ForkedApp app = startFork("tomcat", "2000", false, false, null, null)) {
            JsonObject initial = parseHello(app.initialHello);
            assertTrue("initial HELLO starts with asyncExecutors=true",
                    initial.get("asyncExecutors").getAsBoolean());
            app.runHttpTest("ts/lazy-clean", "/clean");
            assertTrue("Tomcat must keep asyncExecutors=true after /clean window: " + app.lastHello,
                    parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
            String cov1 = app.runHttpTest("ts/lazy-w1", "/lazy-method-ref?ms=50");
            assertTrue("W1 lazy capture must contaminate COV: " + cov1,
                    cov1.contains("untracked-executor:"));
            JsonObject afterW1 = parseHello(app.lastHello);
            assertFalse("W1 lazy capture must refresh HELLO asyncExecutors=false: " + app.lastHello,
                    afterW1.get("asyncExecutors").getAsBoolean());
            app.runHttpTest("ts/lazy-w2", "/lazy-method-ref?ms=50");
            JsonObject reconn = parseHello(app.reconnectAndReadHello());
            assertFalse("lazy capture stays asyncExecutors=false across reconnect",
                    reconn.get("asyncExecutors").getAsBoolean());
        }

        // 3. Spring SimpleApplicationEventMulticaster.setTaskExecutor(plainPool) drops asyncExecutors=false.
        try (ForkedApp app = startFork("tomcat", "2000", false, false, null, null)) {
            assertTrue(parseHello(app.initialHello).get("asyncExecutors").getAsBoolean());
            app.runHttpTest("ts/mc-clean", "/clean");
            assertTrue("Tomcat must keep asyncExecutors=true after /clean before multicaster test: " + app.lastHello,
                    parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
            app.runHttpTest("ts/spring-mc", "/spring-multicaster-plain");
            JsonObject afterMc = parseHello(app.lastHello);
            assertFalse("Spring SimpleApplicationEventMulticaster with plain JDK pool must drop asyncExecutors=false: "
                    + app.lastHello, afterMc.get("asyncExecutors").getAsBoolean());
        }

        // 4. JDK AsynchronousFileChannel usage drops asyncExecutors=false.
        try (ForkedApp app = startFork("tomcat", "2000", false, false, null, null)) {
            assertTrue(parseHello(app.initialHello).get("asyncExecutors").getAsBoolean());
            app.runHttpTest("ts/nio-clean", "/clean");
            assertTrue("Tomcat must keep asyncExecutors=true after /clean before NIO test: " + app.lastHello,
                    parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
            app.runHttpTest("ts/nio-afc", "/nio-async-file");
            JsonObject afterNio = parseHello(app.lastHello);
            assertFalse("JDK AsynchronousFileChannel must drop asyncExecutors=false: " + app.lastHello,
                    afterNio.get("asyncExecutors").getAsBoolean());
        }
    }

    @Test(timeout = 420000)
    public void forkedLibraryAndJdkHandOffsNeverSilentlyDropAsyncLines() throws Exception {
        String spec = System.getProperty("java.specification.version");
        int major = spec.startsWith("1.") ? 8 : Integer.parseInt(spec);
        // Each tuple: {name, minJdk, expectBaselineHonest}
        // Cases whose startup creates an unhooked library/background worker or
        // scheduled outbox poller fail closed at startup (expectBaselineHonest=false);
        // in-window-only hand-offs keep asyncExecutors=true on baseline /clean.
        String[][] cases = {
            {"kafka-produce", "8", "false"},
            {"kafka-direct-produce", "8", "true"},
            {"spring-listenable-callback", "8", "true"},
            {"submission-publisher", "9", "false"},
            {"spring-mc-override", "8", "true"},
            {"queue-worker", "8", "false"},
            {"clq-worker", "8", "false"},
            {"deque-worker", "8", "false"},
            {"collection-add", "8", "false"},
            {"lib-callback", "8", "true"},
            {"scheduled-outbox", "8", "false"},
            {"exec-worker-deque", "8", "false"},
            {"spring-tpte-worker", "8", "false"},
            {"lib-subpool", "8", "true"},
        };
        for (boolean prefixMode : new boolean[] {true, false}) {
            for (String[] tc : cases) {
                String name = tc[0];
                if (major < Integer.parseInt(tc[1])) {
                    continue;
                }
                boolean expectBaseTrue = Boolean.parseBoolean(tc[2]);
                try (ForkedApp app = startFork("handoff-" + name, "80", prefixMode, false, null, null)) {
                    app.runHttpTest("ho/" + name + "-warm", "/clean");
                    // In index mode, DirectKafkaProducerCaller is defined dynamically
                    // outside KEPLOY_JAVA_CLASS_DIRS, so the read-only scan latches
                    // asyncExecutors=false immediately at class load (fail closed).
                    boolean dynamicNonIndexedProducer = "kafka-direct-produce".equals(name) && !prefixMode;
                    if (expectBaseTrue && !dynamicNonIndexedProducer) {
                        assertTrue("mode=" + (prefixMode ? "prefix" : "index") + " case=" + name
                                + " baseline /clean must keep asyncExecutors=true: " + app.lastHello,
                                parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    }
                    if (dynamicNonIndexedProducer) {
                        assertFalse("mode=index case=kafka-direct-produce must fail closed on non-indexed producer load: " + app.lastHello,
                                parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    }
                    String cov1 = app.runHttpTest("ho/" + name + "-w1", "/handoff-" + name + "?ms=400");
                    JsonObject helloAfter1 = parseHello(app.lastHello);
                    String cov2 = app.runHttpTest("ho/" + name + "-next", "/clean");
                    Thread.sleep(700);
                    String cov3 = app.runHttpTest("ho/" + name + "-after700", "/clean");
                    boolean flagged1 = cov1.contains("\"windowCut\":true")
                            || cov1.contains("\"contaminated\"")
                            || cov1.contains("\"unverified\"");
                    boolean asyncOffAtW1 = !helloAfter1.get("asyncExecutors").getAsBoolean();
                    // Strict W1 honesty: W1's own COV must be flagged OR under a non-honest
                    // HELLO BEFORE W1's COV (never relying on a late latch at helloEnd).
                    assertTrue("mode=" + (prefixMode ? "prefix" : "index") + " case=" + name
                            + " must be W1-flagged or latched BEFORE W1 COV: W1=" + cov1
                            + " helloAfter1=" + helloAfter1,
                            flagged1 || asyncOffAtW1);
                    if ("kafka-direct-produce".equals(name) && prefixMode) {
                        assertTrue("kafka-direct-produce must flag W1 COV at the call site: " + cov1,
                                cov1.contains("untracked-async:messaging-produce"));
                    }
                    for (String later : new String[] {cov2, cov3}) {
                        boolean laterFlagged = later.contains("\"windowCut\":true")
                                || later.contains("\"contaminated\"")
                                || later.contains("\"unverified\"");
                        if (!asyncOffAtW1 && later.contains("\"" + ASYNC_TAIL + "\"")) {
                            assertTrue("mode=" + (prefixMode ? "prefix" : "index") + " case=" + name
                                    + " clean later window must not silently hold async lines: " + later,
                                    laterFlagged);
                        }
                    }
                }
            }
        }
    }

    @Test(timeout = 120000)
    public void forkedKafkaListenerHookEmitsTopicAndBeanAttributionInTcpCov() throws Exception {
        try (ForkedApp kafka = startFork("kafka", "2000", false, false, null, null)) {
            JsonObject hello = parseHello(kafka.initialHello);
            assertTrue("listenerContamination must be true", hello.get("listenerContamination").getAsBoolean());
            String cov = kafka.runKafkaTest("ts/kafka-1");
            assertTrue("Kafka listener COV must carry topic + bean attribution: " + cov,
                    cov.contains("\"contaminated\":[\"kafka:orders-topic@"
                            + AsyncHonestyApp.OrdersListenerBean.class.getName() + "\"]"));
        }
    }

    @Test(timeout = 120000)
    public void forkedBootstrapBridgeLoadsInBootstrapClassLoaderAndAgentThreadsNeverLatch() throws Exception {
        try (ForkedApp app = startFork("tomcat", "2000", false, false, null, null)) {
            JsonObject initial = parseHello(app.initialHello);
            assertTrue("initial HELLO must declare asyncExecutors=true with bootstrap sink bridge: " + app.initialHello,
                    initial.get("asyncExecutors").getAsBoolean());
            String covCheck = app.runHttpTest("ts/bootstrap-cl", "/bootstrap-check");
            assertFalse("bootstrap-check must not contaminate COV: " + covCheck, covCheck.contains("contaminated"));
            assertTrue("asyncExecutors must remain true after /bootstrap-check and agent-internal threads: "
                    + app.lastHello, parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
            String covClean = app.runHttpTest("ts/bootstrap-clean", "/clean");
            assertFalse("clean baseline must not contaminate COV: " + covClean, covClean.contains("contaminated"));
            assertTrue("asyncExecutors must remain true after /clean: " + app.lastHello,
                    parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
        }
    }

    @Test(timeout = 300000)
    public void forkedDirectJdkSinkBypassesFailClosedWithExactSinkReasons() throws Exception {
        // Each tuple: {fixture, expectedSinkPrefix, expectAsyncFalseLatch, warmCommonPoolFirst}
        // These invoke JDK sinks via reflection/MethodHandle with zero call-site
        // rewrites, proving each of the 5 core JDK sink hooks independently fails closed.
        String[][] cases = {
            {"reflect-thread-start", "untracked-sink:thread-start:", "false", "false"},
            {"mh-thread-start", "untracked-sink:thread-start:", "false", "false"},
            {"mh-tpe-execute", "untracked-sink:tpe-execute:", "true", "false"},
            {"reflect-stpe-schedule", "untracked-sink:stpe-delayed-execute:", "true", "false"},
            {"reflect-fjp-submit", "untracked-sink:fjp-submit:", "true", "true"},
            {"reflect-timer-schedule", "untracked-sink:timer-sched:", "true", "false"},
        };
        for (String[] tc : cases) {
            String name = tc[0];
            String expectedSink = tc[1];
            boolean expectLatch = Boolean.parseBoolean(tc[2]);
            boolean warmFjp = Boolean.parseBoolean(tc[3]);
            try (ForkedApp app = startFork("sink-" + name, "80", false, false, null, null)) {
                app.runHttpTest("sink/" + name + "-warm", warmFjp ? "/warm-common-pool" : "/clean");
                assertTrue("case=" + name + " baseline must keep asyncExecutors=true: " + app.lastHello,
                        parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                String cov1 = app.runHttpTest("sink/" + name + "-w1", "/sink-" + name + "?ms=250");
                assertTrue("case=" + name + " must fail closed with " + expectedSink + ", got W1=" + cov1,
                        cov1.contains(expectedSink));
                if (expectLatch) {
                    assertFalse("case=" + name + " must latch asyncExecutors=false: " + app.lastHello,
                            parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                }
            }
        }
    }

    @Test(timeout = 180000)
    public void forkedJdk21VirtualThreadSinkBypassesFailClosed() throws Exception {
        String spec = System.getProperty("java.specification.version");
        org.junit.Assume.assumeTrue("Virtual threads require JDK 21+",
                !spec.startsWith("1.") && Integer.parseInt(spec) >= 21);

        try (ForkedApp app = startFork("sink-reflect-vthread-start", "80", false, false, null, null)) {
            app.runHttpTest("vt/reflect-warm", "/clean");
            assertTrue("baseline must keep asyncExecutors=true: " + app.lastHello,
                    parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
            String cov1 = app.runHttpTest("vt/reflect-w1", "/sink-reflect-vthread-start?ms=250");
            assertTrue("reflective VirtualThread.start must fail closed with virtual-thread-start sink: " + cov1,
                    cov1.contains("untracked-sink:virtual-thread-start:"));
        }

        for (String name : new String[] {"vthread-exec-worker", "vthread-exec-inwindow"}) {
            try (ForkedApp app = startFork("sink-" + name, "80", false, false, null, null)) {
                app.runHttpTest("vt/" + name + "-warm", "/clean");
                String cov1 = app.runHttpTest("vt/" + name + "-w1", "/sink-" + name + "?ms=300");
                boolean flagged = cov1.contains("\"contaminated\"") || cov1.contains("\"windowCut\":true");
                boolean asyncOff = !parseHello(app.lastHello).get("asyncExecutors").getAsBoolean();
                assertTrue("JDK 21 virtual-thread executor case=" + name + " must fail closed: W1=" + cov1
                        + " hello=" + app.lastHello, flagged || asyncOff);
            }
        }
    }

    @Test(timeout = 360000)
    public void forkedServletAsyncContextStartAfterCompleteNeverLeaksAcrossServers() throws Exception {
        // Servlet AsyncContext.start(r) where r calls ctx.complete() and then keeps
        // executing AsyncTail.ran() must NEVER silently drop lines from W1 or leak
        // them cleanly into W2, across Tomcat, Jetty, and Undertow in both modes.
        String[] servers = {"tomcat", "jetty", "undertow"};
        for (boolean prefixMode : new boolean[] {true, false}) {
            for (String server : servers) {
                String label = "server=" + server + " mode=" + (prefixMode ? "prefix" : "index");
                // 1. Short endWait=80ms: post-complete runnable outlives END -> W1 must be
                //    windowCut:true AND W2 must carry tail contamination (zero silent leakage).
                try (ForkedApp app = startFork(server, "80", prefixMode, false, null, null)) {
                    JsonObject hello = parseHello(app.initialHello);
                    assertTrue(label + " must declare windowCut=true: " + app.initialHello,
                            hello.get("windowCut").getAsBoolean());
                    String warmCov = app.runHttpTest("ac/" + server + "-warm", "/clean");
                    assertFalse(label + " warm /clean must not be contaminated: " + warmCov,
                            warmCov.contains("contaminated"));
                    assertTrue(label + " must keep asyncExecutors=true after /clean: " + app.lastHello,
                            parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    String cov1 = app.runHttpTest("ac/" + server + "-cut", "/async-after-complete?ms=400");
                    assertTrue(label + " W1 must report windowCut:true: " + cov1,
                            cov1.contains("\"windowCut\":true"));
                    String cov2 = app.runHttpTest("ac/" + server + "-next", "/clean");
                    assertTrue(label + " W2 while post-complete task runs must carry tail:ac/"
                            + server + "-cut: " + cov2,
                            cov2.contains("\"tail:ac/" + server + "-cut\""));
                    Thread.sleep(600);
                    String cov3 = app.runHttpTest("ac/" + server + "-drained", "/clean");
                    assertFalse(label + " W3 after drain must not be windowCut: " + cov3,
                            cov3.contains("windowCut"));
                    assertFalse(label + " W3 after drain must not carry tail:ac/" + server + "-cut: " + cov3,
                            cov3.contains("\"tail:ac/" + server + "-cut\""));
                    assertFalse(label + " W3 after drain must not be contaminated: " + cov3,
                            cov3.contains("contaminated"));
                }

                // 2. Sufficient endWait=2000ms: END waits until the post-complete runnable
                //    finishes -> AsyncTail lands IN-WINDOW inside W1 with zero silent leakage!
                try (ForkedApp app = startFork(server, "2000", prefixMode, false, null, null)) {
                    String warmCov = app.runHttpTest("ac/" + server + "-warm2", "/clean");
                    assertFalse(label + " warm2 /clean must not be contaminated: " + warmCov,
                            warmCov.contains("contaminated"));
                    assertTrue(label + " must keep asyncExecutors=true on warm2: " + app.lastHello,
                            parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    String cov1 = app.runHttpTest("ac/" + server + "-inwindow", "/async-after-complete?ms=250");
                    assertFalse(label + " sufficient wait must not cut: " + cov1, cov1.contains("windowCut"));
                    assertFalse(label + " sufficient wait must not contaminate W1: " + cov1,
                            cov1.contains("contaminated"));
                    assertTrue(label + " post-complete AsyncTail must land IN-WINDOW in W1: " + cov1,
                            cov1.contains("\"" + ASYNC_TAIL + "\""));
                    String cov2 = app.runHttpTest("ac/" + server + "-clean", "/clean");
                    assertFalse(label + " W2 must not contain AsyncTail: " + cov2,
                            cov2.contains("\"" + ASYNC_TAIL + "\""));
                    assertFalse(label + " W2 after in-window completion must be clean: " + cov2,
                            cov2.contains("contaminated"));

                    // 2b. Servlet AsyncContext.dispatch() (Spring MVC Callable & DeferredResult patterns)
                    //     must keep asyncExecutors=true with zero contamination on Tomcat, Jetty, and Undertow.
                    String covCall = app.runHttpTest("ac/" + server + "-dispatch-callable", "/async-dispatch-callable?ms=20",
                            "dispatched-ok");
                    assertFalse(label + " /async-dispatch-callable must not be contaminated: " + covCall,
                            covCall.contains("contaminated"));
                    assertFalse(label + " /async-dispatch-callable must not cut: " + covCall,
                            covCall.contains("windowCut"));
                    assertTrue(label + " /async-dispatch-callable must keep asyncExecutors=true: " + app.lastHello,
                            parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    String covDef = app.runHttpTest("ac/" + server + "-dispatch-deferred", "/async-dispatch-deferred?ms=20",
                            "dispatched-ok");
                    assertFalse(label + " /async-dispatch-deferred must not be contaminated: " + covDef,
                            covDef.contains("contaminated"));
                    assertFalse(label + " /async-dispatch-deferred must not cut: " + covDef,
                            covDef.contains("windowCut"));
                    assertTrue(label + " /async-dispatch-deferred must keep asyncExecutors=true: " + app.lastHello,
                            parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());

                    if ("undertow".equals(server)) {
                        // 2c. Undertow 2.2 background session expiry (InMemorySessionManager$SessionImpl$2#run
                        //     dispatching $2$1 onto XnioWorker.execute from the XNIO timer outside any window)
                        //     must keep asyncExecutors=true with zero contamination.
                        String covSess = app.runHttpTest("ac/ut22-session-create", "/session-expire", "session-armed");
                        assertFalse(label + " /session-expire must not contaminate: " + covSess,
                                covSess.contains("contaminated"));
                        Thread.sleep(2200L);
                        String covAfter = app.runHttpTest("ac/ut22-session-after-expiry", "/clean");
                        assertFalse(label + " window after Undertow 2.2 session expiry must be clean: " + covAfter,
                                covAfter.contains("contaminated"));
                        assertTrue(label + " Undertow 2.2 session expiry must keep asyncExecutors=true: "
                                + app.lastHello,
                                parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    }
                }
            }

            // 3. Reflective escapes into Jetty 9.4 QueuedThreadPool / ScheduledExecutorScheduler
            //    and Undertow 2.2 XnioIoThread must fail closed (never silent).
            for (String path : new String[] {"/escape-jetty-qtp-reflect?ms=200", "/escape-jetty-sched-reflect?ms=200"}) {
                try (ForkedApp app = startFork("jetty", "80", prefixMode, false, null, null)) {
                    app.runHttpTest("ac/jetty-esc-warm", "/clean");
                    assertTrue("jetty94 baseline must keep asyncExecutors=true: " + app.lastHello,
                            parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    String covEsc = app.runHttpTest("ac/jetty-esc", path);
                    assertTrue("jetty94 " + path + " must trip server-executor sink (prefix=" + prefixMode + "): " + covEsc,
                            covEsc.contains("untracked-sink:server-executor:org.eclipse.jetty.util.thread."));
                    assertFalse("jetty94 " + path + " must latch asyncExecutors=false: " + app.lastHello,
                            parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                }
            }
            for (String path : new String[] {"/escape-undertow-io-reflect?ms=200", "/escape-undertow-io-after-reflect?ms=200"}) {
                try (ForkedApp app = startFork("undertow", "80", prefixMode, false, null, null)) {
                    app.runHttpTest("ac/ut22-esc-warm", "/clean");
                    assertTrue("undertow22 baseline must keep asyncExecutors=true: " + app.lastHello,
                            parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    String covEsc = app.runHttpTest("ac/ut22-esc", path);
                    assertTrue("undertow22 " + path + " must trip server-executor sink (prefix=" + prefixMode + "): " + covEsc,
                            covEsc.contains("untracked-sink:server-executor:org.xnio.nio.WorkerThread:"));
                    assertFalse("undertow22 " + path + " must latch asyncExecutors=false: " + app.lastHello,
                            parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                }
            }
        }
    }

    @Test(timeout = 240000)
    public void forkedJakartaTomcat10AsyncContextStartAfterCompleteNeverLeaks() throws Exception {
        // Spring Boot 3/4 Jakarta Servlet row: uses tomcat-embed-core 10.1.34 staged by the
        // JDK 17+ Maven profile into target/tomcat10 (skipped cleanly on JDK 8/11).
        File tomcat10Dir = new File("target/tomcat10");
        File[] jars = tomcat10Dir.isDirectory()
                ? tomcat10Dir.listFiles((d, name) -> name.startsWith("tomcat-embed-core-") && name.endsWith(".jar"))
                : null;
        org.junit.Assume.assumeTrue("Jakarta Tomcat 10 row requires JDK 17+ profile (target/tomcat10)",
                jars != null && jars.length > 0);
        File tomcat10Jar = jars[0];

        File srcDir = tmp.newFolder("jakarta-src");
        File outDir = tmp.newFolder("jakarta-classes");
        File pkgDir = new File(srcDir, "org/example/jakarta");
        assertTrue(pkgDir.mkdirs());
        File tailSrc = new File(pkgDir, "JakartaAsyncTail.java");
        Files.write(tailSrc.toPath(), (
                "package org.example.jakarta;\n"
                + "public final class JakartaAsyncTail {\n"
                + "    private static volatile int hits;\n"
                + "    public static void ran() { hits++; }\n"
                + "}\n").getBytes(StandardCharsets.UTF_8));
        File appSrc = new File(pkgDir, "JakartaTomcatAsyncApp.java");
        Files.write(appSrc.toPath(), (
                "package org.example.jakarta;\n"
                + "import jakarta.servlet.AsyncContext;\n"
                + "import jakarta.servlet.http.HttpServlet;\n"
                + "import jakarta.servlet.http.HttpServletRequest;\n"
                + "import jakarta.servlet.http.HttpServletResponse;\n"
                + "import java.io.File;\n"
                + "import java.io.IOException;\n"
                + "import java.nio.charset.StandardCharsets;\n"
                + "import java.nio.file.Files;\n"
                + "import org.apache.catalina.Context;\n"
                + "import org.apache.catalina.Wrapper;\n"
                + "import org.apache.catalina.startup.Tomcat;\n"
                + "public final class JakartaTomcatAsyncApp {\n"
                + "    public static void main(String[] args) throws Exception {\n"
                + "        File base = Files.createTempDirectory(\"tomcat10-jk\").toFile();\n"
                + "        Tomcat tomcat = new Tomcat();\n"
                + "        tomcat.setBaseDir(base.getPath());\n"
                + "        tomcat.setPort(0);\n"
                + "        Context context = tomcat.addContext(\"\", base.getPath());\n"
                + "        Wrapper w = Tomcat.addServlet(context, \"async\", new HttpServlet() {\n"
                + "            @Override\n"
                + "            protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {\n"
                + "                String path = req.getPathInfo() == null ? \"/\" : req.getPathInfo();\n"
                + "                long ms = req.getParameter(\"ms\") == null ? 0L : Long.parseLong(req.getParameter(\"ms\"));\n"
                + "                if (\"/async-after-complete\".equals(path)) {\n"
                + "                    final AsyncContext ctx = req.startAsync();\n"
                + "                    final long delay = ms;\n"
                + "                    ctx.start(() -> {\n"
                + "                        try {\n"
                + "                            byte[] ok = \"ok\".getBytes(StandardCharsets.UTF_8);\n"
                + "                            HttpServletResponse ar = (HttpServletResponse) ctx.getResponse();\n"
                + "                            ar.setContentType(\"text/plain\");\n"
                + "                            ar.setContentLength(ok.length);\n"
                + "                            ar.getOutputStream().write(ok);\n"
                + "                            ar.flushBuffer();\n"
                + "                        } catch (IOException ignored) {\n"
                + "                        } finally {\n"
                + "                            ctx.complete();\n"
                + "                        }\n"
                + "                        try { Thread.sleep(delay); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                        JakartaAsyncTail.ran();\n"
                + "                    });\n"
                + "                    return;\n"
                + "                }\n"
                + "                byte[] body = \"ok\".getBytes(StandardCharsets.UTF_8);\n"
                + "                resp.setContentType(\"text/plain\");\n"
                + "                resp.setContentLength(body.length);\n"
                + "                resp.getOutputStream().write(body);\n"
                + "                resp.flushBuffer();\n"
                + "            }\n"
                + "        });\n"
                + "        w.setAsyncSupported(true);\n"
                + "        context.addServletMappingDecoded(\"/*\", \"async\");\n"
                + "        tomcat.start();\n"
                + "        System.out.println(\"PORT \" + tomcat.getConnector().getLocalPort());\n"
                + "        System.out.flush();\n"
                + "        while (System.in.read() >= 0) { }\n"
                + "        tomcat.stop();\n"
                + "        System.exit(0);\n"
                + "    }\n"
                + "}\n").getBytes(StandardCharsets.UTF_8));

        javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertNotNull("JDK compiler required for Jakarta Tomcat 10 row", compiler);
        int rc = compiler.run(null, null, null, "-cp", tomcat10Jar.getAbsolutePath(),
                "-d", outDir.getAbsolutePath(), tailSrc.getAbsolutePath(), appSrc.getAbsolutePath());
        assertEquals("compile JakartaTomcatAsyncApp", 0, rc);

        String jakartaTail = "org/example/jakarta/JakartaAsyncTail";
        for (boolean prefixMode : new boolean[] {true, false}) {
            String label = "jakarta-tomcat10 mode=" + (prefixMode ? "prefix" : "index");
            // 1. Short endWait=80ms: post-complete runnable outlives END -> W1 windowCut:true + W2 tail.
            try (ForkedApp app = startJakartaTomcat10Fork(outDir, tomcat10Jar, "80", prefixMode)) {
                JsonObject hello = parseHello(app.initialHello);
                assertTrue(label + " must declare windowCut=true: " + app.initialHello,
                        hello.get("windowCut").getAsBoolean());
                app.runHttpTest("jk/warm", "/clean");
                assertTrue(label + " must keep asyncExecutors=true after /clean: " + app.lastHello,
                        parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                String cov1 = app.runHttpTest("jk/cut", "/async-after-complete?ms=400");
                assertTrue(label + " W1 must report windowCut:true: " + cov1,
                        cov1.contains("\"windowCut\":true"));
                String cov2 = app.runHttpTest("jk/next", "/clean");
                assertTrue(label + " W2 must carry tail:jk/cut: " + cov2,
                        cov2.contains("\"tail:jk/cut\""));
                Thread.sleep(600);
                String cov3 = app.runHttpTest("jk/drained", "/clean");
                assertFalse(label + " W3 after drain must not be windowCut: " + cov3, cov3.contains("windowCut"));
                assertFalse(label + " W3 after drain must not be contaminated: " + cov3,
                        cov3.contains("contaminated"));
                String log = readFile(app.log);
                assertTrue(label + " log must confirm jakarta AsyncContextImpl hook: " + log,
                        log.contains("Keploy dedup counts Servlet AsyncContext.start tasks"
                                + " (org.apache.catalina.core.AsyncContextImpl)"));
            }
            // 2. Sufficient endWait=2000ms: AsyncTail lands IN-WINDOW in W1 with zero contamination.
            try (ForkedApp app = startJakartaTomcat10Fork(outDir, tomcat10Jar, "2000", prefixMode)) {
                String cov1 = app.runHttpTest("jk/inwindow", "/async-after-complete?ms=250");
                assertFalse(label + " sufficient wait must not cut: " + cov1, cov1.contains("windowCut"));
                assertFalse(label + " sufficient wait must not contaminate W1: " + cov1,
                        cov1.contains("contaminated"));
                assertTrue(label + " post-complete JakartaAsyncTail must land IN-WINDOW in W1: " + cov1,
                        cov1.contains("\"" + jakartaTail + "\""));
                String cov2 = app.runHttpTest("jk/clean", "/clean");
                assertFalse(label + " W2 must be clean: " + cov2, cov2.contains("contaminated"));
                assertFalse(label + " W2 must not contain JakartaAsyncTail: " + cov2,
                        cov2.contains("\"" + jakartaTail + "\""));
            }
        }
    }

    private ForkedApp startJakartaTomcat10Fork(File jakartaClassesDir, File tomcat10Jar, String endWait,
            boolean externalJacocoPrefixMode) throws Exception {
        ServerSocket collector = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        collector.setSoTimeout(60000);
        List<String> cmd = new ArrayList<>();
        cmd.add(new File(System.getProperty("java.home"), "bin/java").getPath());
        cmd.add("-Djava.io.tmpdir=" + tmp.newFolder().getPath());
        if (externalJacocoPrefixMode) {
            File jacocoJar = tmp.newFile("jacocoagent-jk-" + System.nanoTime() + ".jar");
            AgentJar.extractTo(jacocoJar);
            cmd.add("-javaagent:" + jacocoJar.getPath() + "=includes=org.example.*,output=none");
        }
        cmd.add("-javaagent:" + sdkJar().getPath());

        List<String> cp = new ArrayList<>();
        cp.add(jakartaClassesDir.getAbsolutePath());
        File[] tomcat10Jars = tomcat10Jar.getParentFile().listFiles((d, name) -> name.endsWith(".jar"));
        if (tomcat10Jars != null) {
            for (File jar : tomcat10Jars) {
                cp.add(jar.getAbsolutePath());
            }
        } else {
            cp.add(tomcat10Jar.getAbsolutePath());
        }
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            String base = new File(entry).getName();
            if (base.startsWith("tomcat-embed-") || base.startsWith("tomcat-annotations-")
                    || base.startsWith("javax.servlet") || base.startsWith("jetty-")
                    || base.startsWith("undertow-")) {
                continue;
            }
            cp.add(new File(entry).getAbsolutePath());
        }
        cmd.add("-cp");
        cmd.add(String.join(File.pathSeparator, cp));
        cmd.add("org.example.jakarta.JakartaTomcatAsyncApp");

        File log = tmp.newFile("fork-jakarta-tomcat10-" + System.nanoTime() + ".log");
        ProcessBuilder pb = new ProcessBuilder(cmd)
                .directory(tmp.newFolder())
                .redirectErrorStream(true)
                .redirectOutput(log);
        Map<String, String> env = pb.environment();
        env.keySet().removeIf(k -> k.startsWith("KEPLOY_") || k.equals("JAVA_TOOL_OPTIONS")
                || k.equals("JDK_JAVA_OPTIONS") || k.equals("_JAVA_OPTIONS"));
        if (!externalJacocoPrefixMode) {
            env.put("KEPLOY_JAVA_CLASS_DIRS", jakartaClassesDir.getAbsolutePath());
        }
        env.put("KEPLOY_COVERAGE_ENDPOINT", "127.0.0.1:" + collector.getLocalPort());
        env.put("KEPLOY_JAVA_DEDUP_WARMUP_DISABLED", "true");
        env.put("KEPLOY_JAVA_END_WAIT_MS", endWait);
        env.put("KEPLOY_DEDUP_POD_UID", "pod-uid-jk");
        env.put("KEPLOY_DEDUP_POD_NAME", "pod-name-jk");
        env.put("KEPLOY_DEDUP_SESSION_ID", "session-jk");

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

    @Test(timeout = 900000)
    public void forkedJakartaJetty11Jetty12AndUndertow23DedupSafelyAndFailClosedOnEscapes() throws Exception {
        // Spring Boot 3/4 Jakarta Servlet rows: Jetty 11.0.24, Jetty 12.0.16 (ee10),
        // Jetty 12.1.15 (ee11), and Undertow 2.3.18 staged by the JDK 17+ Maven profile
        // (skipped cleanly on JDK 8/11).
        File jetty11Dir = new File("target/jetty11");
        File jetty12Dir = new File("target/jetty12");
        File jetty121Dir = new File("target/jetty121");
        File undertow23Dir = new File("target/undertow23");
        org.junit.Assume.assumeTrue("Jakarta Jetty 11/12/12.1 & Undertow 2.3 rows require JDK 17+ profile",
                hasJars(jetty11Dir) && hasJars(jetty12Dir) && hasJars(jetty121Dir) && hasJars(undertow23Dir));

        // 1. Jetty 11.0.24: asyncExecutors=true, windowCut=true, clean dedup, AsyncContext.start 80ms/2000ms.
        verifyJakartaServerFork("jetty11", jetty11Dir, "org.example.jkj11", "JakartaJetty11App",
                buildJakartaJetty11Source(), false, false);

        // 2. Jetty 12.0.16 (ee10): asyncExecutors=true, windowCut=true, clean dedup, AsyncContext.start 80ms/2000ms,
        //    AsyncContext.dispatch (Callable/DeferredResult), AND adversarial escapes fail closed.
        verifyJakartaServerFork("jetty12", jetty12Dir, "org.example.jkj12", "JakartaJetty12App",
                buildJakartaJetty12Source("org.example.jkj12", "ee10"), true, false);

        // 3. Jetty 12.1.15 (ee11, Spring Boot 4 on Jetty): asyncExecutors=true, windowCut=true, clean dedup,
        //    AsyncContext.start 80ms/2000ms, AsyncContext.dispatch (Callable/DeferredResult via ee11
        //    ServletChannelState#scheduleDispatch + VirtualThreads#execute), AND adversarial escapes fail closed.
        verifyJakartaServerFork("jetty121", jetty121Dir, "org.example.jkj121", "JakartaJetty12App",
                buildJakartaJetty12Source("org.example.jkj121", "ee11"), true, false);

        // 4. Undertow 2.3.18: asyncExecutors=true, windowCut=true, clean dedup (0 contamination despite lazy
        //    XNIO-1 task-* worker spawn), AsyncContext.start 80ms/2000ms, AND adversarial escapes:
        //    - in-window XnioWorker.execute is tracked (no silent leak)
        //    - outside-window XnioWorker.execute latches asyncExecutors=false
        //    - user-created EnhancedQueueExecutor still fails closed (never allowlisted).
        verifyJakartaServerFork("undertow23", undertow23Dir, "org.example.jkut23", "JakartaUndertow23App",
                buildJakartaUndertow23Source(), false, true);
    }

    private static boolean hasJars(File dir) {
        if (!dir.isDirectory()) {
            return false;
        }
        File[] jars = dir.listFiles((d, name) -> name.endsWith(".jar"));
        return jars != null && jars.length > 0;
    }

    private void verifyJakartaServerFork(String serverName, File depsDir, String pkg, String mainSimpleName,
            String mainSource, boolean checkJettyImmediateEscape, boolean checkUndertowEscapes) throws Exception {
        File srcDir = tmp.newFolder("jk-" + serverName + "-src");
        File outDir = tmp.newFolder("jk-" + serverName + "-classes");
        File libDir = tmp.newFolder("jk-" + serverName + "-lib");
        File pkgDir = new File(srcDir, pkg.replace('.', '/'));
        assertTrue(pkgDir.mkdirs());
        File tailSrc = new File(pkgDir, "JakartaAsyncTail.java");
        Files.write(tailSrc.toPath(), (
                "package " + pkg + ";\n"
                + "public final class JakartaAsyncTail {\n"
                + "    private static volatile int hits;\n"
                + "    public static void ran() { hits++; }\n"
                + "}\n").getBytes(StandardCharsets.UTF_8));
        File appSrc = new File(pkgDir, mainSimpleName + ".java");
        Files.write(appSrc.toPath(), mainSource.getBytes(StandardCharsets.UTF_8));

        String depsCp = joinDirJars(depsDir);
        javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertNotNull("JDK compiler required for " + serverName, compiler);
        // Compile a non-app third-party helper into libDir (on -cp, NOT in KEPLOY_JAVA_CLASS_DIRS
        // and NOT in org.example.*) so ServerEntries never rewrites its call sites.
        File libPkgDir = new File(srcDir, "com/thirdparty");
        assertTrue(libPkgDir.mkdirs());
        File libSrc = new File(libPkgDir, "LibHandOff.java");
        if (checkJettyImmediateEscape) {
            Files.write(libSrc.toPath(), (
                    "package com.thirdparty;\n"
                    + "import java.util.concurrent.TimeUnit;\n"
                    + "import org.eclipse.jetty.util.thread.QueuedThreadPool;\n"
                    + "import org.eclipse.jetty.util.thread.Scheduler;\n"
                    + "public final class LibHandOff {\n"
                    + "    public static void execQtp(QueuedThreadPool qtp, Runnable r) { qtp.execute(r); }\n"
                    + "    public static void sched(Scheduler s, Runnable r, long ms) { s.schedule(r, ms, TimeUnit.MILLISECONDS); }\n"
                    + "    public static void schedDuration(Scheduler s, Runnable r, long ms) { s.schedule(r, java.time.Duration.ofMillis(ms)); }\n"
                    + "    public static void execContext(org.eclipse.jetty.server.Context c, Runnable r) { c.execute(r); }\n"
                    + "}\n").getBytes(StandardCharsets.UTF_8));
            assertEquals("compile Jetty LibHandOff", 0, compiler.run(null, null, null,
                    "-cp", depsCp, "-d", libDir.getAbsolutePath(), libSrc.getAbsolutePath()));
        } else if (checkUndertowEscapes) {
            Files.write(libSrc.toPath(), (
                    "package com.thirdparty;\n"
                    + "import java.util.concurrent.TimeUnit;\n"
                    + "import org.xnio.XnioIoThread;\n"
                    + "public final class LibHandOff {\n"
                    + "    public static void execIo(XnioIoThread io, Runnable r) { io.execute(r); }\n"
                    + "    public static void afterIo(XnioIoThread io, Runnable r, long ms) { io.executeAfter(r, ms, TimeUnit.MILLISECONDS); }\n"
                    + "    public static void workerUtilsAfter(XnioIoThread ioThread, Runnable r, long ms) { io.undertow.util.WorkerUtils.executeAfter(ioThread, r, ms, TimeUnit.MILLISECONDS); }\n"
                    + "}\n").getBytes(StandardCharsets.UTF_8));
            assertEquals("compile Undertow LibHandOff", 0, compiler.run(null, null, null,
                    "-cp", depsCp, "-d", libDir.getAbsolutePath(), libSrc.getAbsolutePath()));
        }
        int rc = compiler.run(null, null, null, "-cp", depsCp + File.pathSeparator + libDir.getAbsolutePath(),
                "-d", outDir.getAbsolutePath(), tailSrc.getAbsolutePath(), appSrc.getAbsolutePath());
        assertEquals("compile " + mainSimpleName, 0, rc);

        String tailPath = pkg.replace('.', '/') + "/JakartaAsyncTail";
        String fqcn = pkg + "." + mainSimpleName;
        for (boolean prefixMode : new boolean[] {true, false}) {
            String label = serverName + " mode=" + (prefixMode ? "prefix" : "index");
            // (a) Short endWait=80ms: clean requests stay uncontaminated with asyncExecutors=true,
            //     and AsyncContext.start after complete() flags windowCut:true + W2 tail + clean W3 drain.
            try (ForkedApp app = startJakartaIsolatedFork(serverName, outDir, libDir, depsDir, fqcn, "80",
                    prefixMode, null)) {
                JsonObject hello = parseHello(app.initialHello);
                assertTrue(label + " must declare windowCut=true: " + app.initialHello,
                        hello.get("windowCut").getAsBoolean());
                String warm1 = app.runHttpTest("jk/" + serverName + "-w1", "/clean");
                assertFalse(label + " W1 /clean must not be contaminated: " + warm1,
                        warm1.contains("contaminated"));
                assertTrue(label + " must keep asyncExecutors=true after W1 /clean: " + app.lastHello
                        + "\nlog:\n" + readFile(app.log),
                        parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                String warm2 = app.runHttpTest("jk/" + serverName + "-w2", "/clean");
                assertFalse(label + " W2 /clean must not be contaminated: " + warm2,
                        warm2.contains("contaminated"));
                String warm3 = app.runHttpTest("jk/" + serverName + "-w3", "/clean");
                assertFalse(label + " W3 /clean must not be contaminated: " + warm3,
                        warm3.contains("contaminated"));
                String lines2 = extractExecutedLines(warm2);
                String lines3 = extractExecutedLines(warm3);
                assertFalse(label + " /clean must record non-empty executedLinesByFile",
                        "{}".equals(lines2));
                assertEquals(label + " identical /clean requests must produce identical executedLinesByFile",
                        lines2, lines3);

                String cov1 = app.runHttpTest("jk/" + serverName + "-cut", "/async-after-complete?ms=400");
                assertTrue(label + " W1 must report windowCut:true: " + cov1,
                        cov1.contains("\"windowCut\":true"));
                String cov2 = app.runHttpTest("jk/" + serverName + "-next", "/clean");
                assertTrue(label + " W2 must carry tail:jk/" + serverName + "-cut: " + cov2,
                        cov2.contains("\"tail:jk/" + serverName + "-cut\""));
                Thread.sleep(600);
                String cov3 = app.runHttpTest("jk/" + serverName + "-drained", "/clean");
                assertFalse(label + " W3 after drain must not be windowCut: " + cov3, cov3.contains("windowCut"));
                assertFalse(label + " W3 after drain must not be contaminated: " + cov3,
                        cov3.contains("contaminated"));
            }

            // (b) Sufficient endWait=2000ms: AsyncTail lands IN-WINDOW in W1 with zero contamination.
            try (ForkedApp app = startJakartaIsolatedFork(serverName, outDir, libDir, depsDir, fqcn, "2000",
                    prefixMode, null)) {
                String cov1 = app.runHttpTest("jk/" + serverName + "-inwin", "/async-after-complete?ms=250");
                assertFalse(label + " sufficient wait must not cut: " + cov1, cov1.contains("windowCut"));
                assertFalse(label + " sufficient wait must not contaminate W1: " + cov1,
                        cov1.contains("contaminated"));
                assertTrue(label + " post-complete JakartaAsyncTail must land IN-WINDOW in W1: " + cov1,
                        cov1.contains("\"" + tailPath + "\""));
                assertTrue(label + " must keep asyncExecutors=true after in-window async: " + app.lastHello,
                        parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                String cov2 = app.runHttpTest("jk/" + serverName + "-clean", "/clean");
                assertFalse(label + " W2 must be clean: " + cov2, cov2.contains("contaminated"));
                assertFalse(label + " W2 must not contain JakartaAsyncTail: " + cov2,
                        cov2.contains("\"" + tailPath + "\""));

                // Servlet AsyncContext.dispatch() (Spring MVC Callable & DeferredResult patterns)
                // must keep asyncExecutors=true with zero contamination on Jetty 11/12 & Undertow 2.3.
                String covCall = app.runHttpTest("jk/" + serverName + "-dispatch-callable", "/async-dispatch-callable?ms=20",
                        "dispatched-ok");
                assertFalse(label + " /async-dispatch-callable must not be contaminated: " + covCall,
                        covCall.contains("contaminated"));
                assertFalse(label + " /async-dispatch-callable must not cut: " + covCall,
                        covCall.contains("windowCut"));
                assertTrue(label + " /async-dispatch-callable must keep asyncExecutors=true: " + app.lastHello
                        + "\nlog:\n" + readFile(app.log),
                        parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                String covDef = app.runHttpTest("jk/" + serverName + "-dispatch-deferred", "/async-dispatch-deferred?ms=20",
                        "dispatched-ok");
                assertFalse(label + " /async-dispatch-deferred must not be contaminated: " + covDef,
                        covDef.contains("contaminated"));
                assertFalse(label + " /async-dispatch-deferred must not cut: " + covDef,
                        covDef.contains("windowCut"));
                assertTrue(label + " /async-dispatch-deferred must keep asyncExecutors=true: " + app.lastHello
                        + "\nlog:\n" + readFile(app.log),
                        parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
            }
        }

        // (c) Adversarial escape rows proving zero false removals on Jetty 12 & Undertow 2.3.
        if (checkJettyImmediateEscape) {
            try (ForkedApp app = startJakartaIsolatedFork(serverName + "-esc", outDir, libDir, depsDir, fqcn, "2000",
                    false, null)) {
                app.runHttpTest("jk/j12-warm", "/clean");
                assertTrue("Jetty 12 baseline must keep asyncExecutors=true: " + app.lastHello,
                        parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                String covEsc = app.runHttpTest("jk/j12-imm", "/escape-immediate");
                assertTrue("Jetty 12 ThreadPool.executeImmediately must contaminate W1: " + covEsc,
                        covEsc.contains("contaminated"));
                assertFalse("Jetty 12 ThreadPool.executeImmediately must latch asyncExecutors=false: "
                        + app.lastHello, parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
            }
            // Reflective and non-app-library escapes into Jetty 12 QueuedThreadPool & ScheduledExecutorScheduler.
            for (boolean pm : new boolean[] {true, false}) {
                for (String path : new String[] {
                    "/escape-qtp-reflect?ms=200", "/escape-sched-reflect?ms=200",
                    "/escape-qtp-lib?ms=200", "/escape-sched-lib?ms=200",
                    "/escape-reserved-try?ms=200",
                    "/escape-sched-duration-lib?ms=200", "/escape-server-context-lib?ms=200",
                    "/escape-cyclic-timeout?ms=200",
                    "/escape-cyclic-timeouts?ms=200",
                    "/escape-idle-timeout?ms=200",
                    "/escape-socket-endpoint-idle?ms=200"
                }) {
                    try (ForkedApp app = startJakartaIsolatedFork(serverName + "-srv-esc", outDir, libDir, depsDir,
                            fqcn, "80", pm, null)) {
                        app.runHttpTest("jk/j12-srv-warm", "/clean");
                        assertTrue("Jetty 12 baseline must keep asyncExecutors=true: " + app.lastHello,
                                parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                        String covEsc = app.runHttpTest("jk/j12-srv-esc", path);
                        assertTrue("Jetty 12 " + path + " must trip server-executor sink (prefix=" + pm + "): " + covEsc,
                                covEsc.contains("untracked-sink:server-executor:org.eclipse.jetty."));
                        assertFalse("Jetty 12 " + path + " must latch asyncExecutors=false: " + app.lastHello,
                                parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    }
                }
            }
        }
        if (checkUndertowEscapes) {
            // (c1) Direct in-window XnioWorker.execute is tracked (2000ms IN-WINDOW cleanly).
            try (ForkedApp app = startJakartaIsolatedFork(serverName + "-xnio-inwin", outDir, libDir, depsDir, fqcn,
                    "2000", false, null)) {
                String cov = app.runHttpTest("jk/ut-xnio-inwin", "/xnio-exec?ms=200");
                assertFalse("in-window XnioWorker.execute must not cut under 2000ms: " + cov,
                        cov.contains("windowCut"));
                assertFalse("in-window XnioWorker.execute must not contaminate: " + cov,
                        cov.contains("contaminated"));
                assertTrue("in-window XnioWorker.execute must capture JakartaAsyncTail IN-WINDOW: " + cov,
                        cov.contains("\"" + tailPath + "\""));
            }
            // (c1b) Undertow 2.3 background session expiry (InMemorySessionManager$SessionImpl$2#run
            //       dispatching $2$1 onto XnioWorker.execute from the XNIO timer outside any window)
            //       must keep asyncExecutors=true and clean windows in both modes, while an app's
            //       own outside-window XnioWorker.execute still latches asyncExecutors=false.
            for (boolean pm : new boolean[] {true, false}) {
                try (ForkedApp app = startJakartaIsolatedFork(serverName + "-session-expiry", outDir, libDir, depsDir,
                        fqcn, "2000", pm, null)) {
                    app.runHttpTest("jk/ut-sess-warm", "/clean");
                    assertTrue("Undertow 2.3 baseline must keep asyncExecutors=true: " + app.lastHello,
                            parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    String covCreate = app.runHttpTest("jk/ut-sess-create", "/session-expire");
                    assertFalse("Undertow 2.3 /session-expire must not contaminate (prefix=" + pm + "): " + covCreate,
                            covCreate.contains("contaminated"));
                    Thread.sleep(2200L);
                    String covAfter = app.runHttpTest("jk/ut-sess-after-expiry", "/clean");
                    assertFalse("Undertow 2.3 window after session expiry must be clean (prefix=" + pm + "): "
                            + covAfter, covAfter.contains("contaminated"));
                    assertTrue("Undertow 2.3 session expiry must keep asyncExecutors=true (prefix=" + pm + "): "
                            + app.lastHello, parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                }
            }
            // (c2) Outside-window XnioWorker.execute at startup must latch asyncExecutors=false.
            try (ForkedApp app = startJakartaIsolatedFork(serverName + "-xnio-boot", outDir, libDir, depsDir, fqcn,
                    "2000", false, "boot-xnio-outside")) {
                app.runHttpTest("jk/ut-boot-warm", "/clean");
                assertFalse("outside-window XnioWorker.execute at startup must latch asyncExecutors=false: "
                        + app.lastHello, parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
            }
            // (c3a) In-window XnioIoThread.executeAfter queues the task on an I/O selector thread
            //       (no JDK sink, no window permit): it runs after END, so W1 must be flagged and
            //       the tail must never land silently in a later window, in both modes.
            for (boolean pm : new boolean[] {true, false}) {
                try (ForkedApp app = startJakartaIsolatedFork(serverName + "-io-after", outDir, libDir, depsDir, fqcn,
                        "80", pm, null)) {
                    app.runHttpTest("jk/ut-io-after-warm", "/clean");
                    assertTrue("Undertow 2.3 baseline must keep asyncExecutors=true: " + app.lastHello,
                            parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    String cov1 = app.runHttpTest("jk/ut-io-after", "/xnio-io-after?ms=300");
                    assertFalse("executeAfter tail must not run inside W1: " + cov1,
                            cov1.contains("\"" + tailPath + "\""));
                    assertTrue("in-window XnioIoThread.executeAfter must contaminate W1 (prefix=" + pm + "): " + cov1,
                            cov1.contains("untracked-async:xnio-execute-after")
                                    || cov1.contains("untracked-sink:server-executor:org.xnio.nio.WorkerThread:"));
                    String cov2 = app.runHttpTest("jk/ut-io-after-next", "/sleep-clean");
                    Thread.sleep(500);
                    String cov3 = app.runHttpTest("jk/ut-io-after-drained", "/clean");
                    for (String later : new String[] {cov2, cov3}) {
                        if (later.contains("\"" + tailPath + "\"")) {
                            assertTrue("a window holding the executeAfter tail must be flagged: " + later,
                                    later.contains("contaminated") || later.contains("unverified"));
                        }
                    }
                }
                // (c3b) Reflective and non-app-library hand-offs to XnioIoThread.execute / executeAfter
                //       and Undertow's public WorkerUtils.executeAfter forwarder.
                for (String path : new String[] {
                    "/escape-io-exec-reflect?ms=200", "/escape-io-after-reflect?ms=200",
                    "/escape-io-exec-lib?ms=200", "/escape-io-after-lib?ms=200",
                    "/escape-worker-utils-after-lib?ms=200", "/escape-worker-utils-after?ms=200"
                }) {
                    try (ForkedApp app = startJakartaIsolatedFork(serverName + "-io-esc", outDir, libDir, depsDir, fqcn,
                            "80", pm, null)) {
                        app.runHttpTest("jk/ut-io-esc-warm", "/clean");
                        assertTrue("Undertow 2.3 baseline must keep asyncExecutors=true: " + app.lastHello,
                                parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                        String covEsc = app.runHttpTest("jk/ut-io-esc", path);
                        assertTrue("Undertow 2.3 " + path + " must trip server-executor sink (prefix=" + pm + "): " + covEsc,
                                covEsc.contains("untracked-sink:server-executor:org.xnio.nio.WorkerThread:"));
                        assertFalse("Undertow 2.3 " + path + " must latch asyncExecutors=false: " + app.lastHello,
                                parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    }
                }
            }
            // (c3) User-created EnhancedQueueExecutor must STILL fail closed (never allowlisted).
            try (ForkedApp app = startJakartaIsolatedFork(serverName + "-eqe-escape", outDir, libDir, depsDir, fqcn,
                    "2000", false, null)) {
                app.runHttpTest("jk/ut-eqe-warm", "/clean");
                assertTrue("Undertow 2.3 baseline must keep asyncExecutors=true: " + app.lastHello,
                        parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                String covEsc = app.runHttpTest("jk/ut-eqe-w1", "/escape-user-eqe");
                assertTrue("user-created EnhancedQueueExecutor must trip JDK Thread.start sink: cov=" + covEsc
                        + " hello=" + app.lastHello,
                        covEsc.contains("untracked-sink:thread-start:org.jboss.threads.EnhancedQueueExecutor"));
                assertTrue("user-created EnhancedQueueExecutor must mark window contaminated: cov=" + covEsc,
                        covEsc.contains("\"contaminated\":["));
            }
        }
    }

    private static String extractExecutedLines(String covJson) {
        String json = covJson.startsWith("COV ") ? covJson.substring("COV ".length()) : covJson;
        assertTrue("expected COV JSON object, got: " + covJson, json.startsWith("{"));
        JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
        assertTrue("expected executedLinesByFile in COV JSON: " + covJson, obj.has("executedLinesByFile"));
        return obj.get("executedLinesByFile").toString();
    }

    private static String joinDirJars(File dir) {
        File[] jars = dir.listFiles((d, name) -> name.endsWith(".jar"));
        assertNotNull("no jars in " + dir, jars);
        List<String> paths = new ArrayList<>();
        for (File jar : jars) {
            paths.add(jar.getAbsolutePath());
        }
        return String.join(File.pathSeparator, paths);
    }

    private ForkedApp startJakartaIsolatedFork(String tag, File classesDir, File extraLibDir, File depsDir,
            String mainClass, String endWait, boolean externalJacocoPrefixMode, String extraArg) throws Exception {
        ServerSocket collector = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        collector.setSoTimeout(60000);
        List<String> cmd = new ArrayList<>();
        cmd.add(new File(System.getProperty("java.home"), "bin/java").getPath());
        cmd.add("-Djava.io.tmpdir=" + tmp.newFolder().getPath());
        if (externalJacocoPrefixMode) {
            File jacocoJar = tmp.newFile("jacocoagent-" + tag + "-" + System.nanoTime() + ".jar");
            AgentJar.extractTo(jacocoJar);
            cmd.add("-javaagent:" + jacocoJar.getPath() + "=includes=org.example.*,output=none");
        }
        cmd.add("-javaagent:" + sdkJar().getPath());
        List<String> cp = new ArrayList<>();
        cp.add(classesDir.getAbsolutePath());
        if (extraLibDir != null) {
            cp.add(extraLibDir.getAbsolutePath());
        }
        File[] depJars = depsDir.listFiles((d, name) -> name.endsWith(".jar"));
        assertNotNull("no jars in " + depsDir, depJars);
        for (File jar : depJars) {
            cp.add(jar.getAbsolutePath());
        }
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            String base = new File(entry).getName();
            if (base.startsWith("tomcat-embed-") || base.startsWith("tomcat-annotations-")
                    || base.startsWith("javax.servlet") || base.startsWith("jakarta.servlet")
                    || base.startsWith("jakarta.annotation") || base.startsWith("jetty-")
                    || base.startsWith("undertow-") || base.startsWith("xnio-")
                    || base.startsWith("jboss-threads-") || base.startsWith("jboss-logging-")
                    || base.startsWith("wildfly-") || base.startsWith("slf4j-")) {
                continue;
            }
            cp.add(new File(entry).getAbsolutePath());
        }
        cmd.add("-cp");
        cmd.add(String.join(File.pathSeparator, cp));
        cmd.add(mainClass);
        if (extraArg != null) {
            cmd.add(extraArg);
        }

        File log = tmp.newFile("fork-" + tag + "-" + System.nanoTime() + ".log");
        ProcessBuilder pb = new ProcessBuilder(cmd)
                .directory(tmp.newFolder())
                .redirectErrorStream(true)
                .redirectOutput(log);
        Map<String, String> env = pb.environment();
        env.keySet().removeIf(k -> k.startsWith("KEPLOY_") || k.equals("JAVA_TOOL_OPTIONS")
                || k.equals("JDK_JAVA_OPTIONS") || k.equals("_JAVA_OPTIONS"));
        if (!externalJacocoPrefixMode) {
            env.put("KEPLOY_JAVA_CLASS_DIRS", classesDir.getAbsolutePath());
        }
        env.put("KEPLOY_COVERAGE_ENDPOINT", "127.0.0.1:" + collector.getLocalPort());
        env.put("KEPLOY_JAVA_DEDUP_WARMUP_DISABLED", "true");
        env.put("KEPLOY_JAVA_END_WAIT_MS", endWait);
        env.put("KEPLOY_DEDUP_POD_UID", "pod-uid-" + tag);
        env.put("KEPLOY_DEDUP_POD_NAME", "pod-name-" + tag);
        env.put("KEPLOY_DEDUP_SESSION_ID", "session-" + tag);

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

    private static String buildJakartaJetty11Source() {
        return "package org.example.jkj11;\n"
                + "import jakarta.servlet.AsyncContext;\n"
                + "import jakarta.servlet.http.HttpServlet;\n"
                + "import jakarta.servlet.http.HttpServletRequest;\n"
                + "import jakarta.servlet.http.HttpServletResponse;\n"
                + "import java.io.IOException;\n"
                + "import java.nio.charset.StandardCharsets;\n"
                + "import org.eclipse.jetty.server.Server;\n"
                + "import org.eclipse.jetty.server.ServerConnector;\n"
                + "import org.eclipse.jetty.servlet.ServletContextHandler;\n"
                + "import org.eclipse.jetty.servlet.ServletHolder;\n"
                + "public final class JakartaJetty11App {\n"
                + "    private static final java.util.concurrent.ExecutorService DEFERRED_POOL = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {\n"
                + "        Thread t = new Thread(r, \"j11-deferred\"); t.setDaemon(true); return t;\n"
                + "    });\n"
                + "    public static void main(String[] args) throws Exception {\n"
                + "        Server server = new Server(0);\n"
                + "        ServletContextHandler ctx = new ServletContextHandler();\n"
                + "        ServletHolder h = new ServletHolder(new HttpServlet() {\n"
                + "            @Override\n"
                + "            protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {\n"
                + "                String path = req.getRequestURI();\n"
                + "                long ms = req.getParameter(\"ms\") == null ? 0L : Long.parseLong(req.getParameter(\"ms\"));\n"
                + "                if (\"/async-dispatch-callable\".equals(path)) {\n"
                + "                    final AsyncContext ac = req.startAsync();\n"
                + "                    ac.start(() -> {\n"
                + "                        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                        ac.dispatch(\"/async-dispatch-done\");\n"
                + "                    });\n"
                + "                    return;\n"
                + "                }\n"
                + "                if (\"/async-dispatch-deferred\".equals(path)) {\n"
                + "                    final AsyncContext ac = req.startAsync();\n"
                + "                    DEFERRED_POOL.submit(() -> {\n"
                + "                        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                        ac.dispatch(\"/async-dispatch-done\");\n"
                + "                    });\n"
                + "                    return;\n"
                + "                }\n"
                + "                if (\"/async-dispatch-done\".equals(path)) {\n"
                + "                    byte[] ok = \"dispatched-ok\".getBytes(StandardCharsets.UTF_8);\n"
                + "                    resp.setContentType(\"text/plain\");\n"
                + "                    resp.setContentLength(ok.length);\n"
                + "                    resp.getOutputStream().write(ok);\n"
                + "                    resp.flushBuffer();\n"
                + "                    return;\n"
                + "                }\n"
                + "                if (\"/async-after-complete\".equals(path)) {\n"
                + "                    final AsyncContext ac = req.startAsync();\n"
                + "                    ac.start(() -> {\n"
                + "                        try {\n"
                + "                            byte[] ok = \"ok\".getBytes(StandardCharsets.UTF_8);\n"
                + "                            HttpServletResponse ar = (HttpServletResponse) ac.getResponse();\n"
                + "                            ar.setContentType(\"text/plain\");\n"
                + "                            ar.setContentLength(ok.length);\n"
                + "                            ar.getOutputStream().write(ok);\n"
                + "                            ar.flushBuffer();\n"
                + "                        } catch (IOException ignored) {\n"
                + "                        } finally {\n"
                + "                            ac.complete();\n"
                + "                        }\n"
                + "                        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                        JakartaAsyncTail.ran();\n"
                + "                    });\n"
                + "                    return;\n"
                + "                }\n"
                + "                byte[] body = \"ok\".getBytes(StandardCharsets.UTF_8);\n"
                + "                resp.setContentType(\"text/plain\");\n"
                + "                resp.setContentLength(body.length);\n"
                + "                resp.getOutputStream().write(body);\n"
                + "                resp.flushBuffer();\n"
                + "            }\n"
                + "        });\n"
                + "        h.setAsyncSupported(true);\n"
                + "        ctx.addServlet(h, \"/*\");\n"
                + "        server.setHandler(ctx);\n"
                + "        server.start();\n"
                + "        System.out.println(\"PORT \" + ((ServerConnector) server.getConnectors()[0]).getLocalPort());\n"
                + "        System.out.flush();\n"
                + "        while (System.in.read() >= 0) { }\n"
                + "        server.stop();\n"
                + "        System.exit(0);\n"
                + "    }\n"
                + "}\n";
    }

    private static String buildJakartaJetty12Source(String pkg, String eePkg) {
        return "package " + pkg + ";\n"
                + "import jakarta.servlet.AsyncContext;\n"
                + "import jakarta.servlet.http.HttpServlet;\n"
                + "import jakarta.servlet.http.HttpServletRequest;\n"
                + "import jakarta.servlet.http.HttpServletResponse;\n"
                + "import java.io.IOException;\n"
                + "import java.nio.charset.StandardCharsets;\n"
                + "import org.eclipse.jetty." + eePkg + ".servlet.ServletContextHandler;\n"
                + "import org.eclipse.jetty." + eePkg + ".servlet.ServletHolder;\n"
                + "import org.eclipse.jetty.server.Server;\n"
                + "import org.eclipse.jetty.server.ServerConnector;\n"
                + "import org.eclipse.jetty.util.thread.ThreadPool;\n"
                + "public final class JakartaJetty12App {\n"
                + "    private static final java.util.concurrent.ExecutorService DEFERRED_POOL = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {\n"
                + "        Thread t = new Thread(r, \"j12-deferred\"); t.setDaemon(true); return t;\n"
                + "    });\n"
                + "    public static void main(String[] args) throws Exception {\n"
                + "        final Server server = new Server(0);\n"
                + "        ServletContextHandler ctx = new ServletContextHandler();\n"
                + "        ServletHolder h = new ServletHolder(new HttpServlet() {\n"
                + "            @Override\n"
                + "            protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {\n"
                + "                String path = req.getRequestURI();\n"
                + "                long ms = req.getParameter(\"ms\") == null ? 0L : Long.parseLong(req.getParameter(\"ms\"));\n"
                + "                if (\"/async-dispatch-callable\".equals(path)) {\n"
                + "                    final AsyncContext ac = req.startAsync();\n"
                + "                    ac.start(() -> {\n"
                + "                        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                        ac.dispatch(\"/async-dispatch-done\");\n"
                + "                    });\n"
                + "                    return;\n"
                + "                }\n"
                + "                if (\"/async-dispatch-deferred\".equals(path)) {\n"
                + "                    final AsyncContext ac = req.startAsync();\n"
                + "                    DEFERRED_POOL.submit(() -> {\n"
                + "                        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                        ac.dispatch(\"/async-dispatch-done\");\n"
                + "                    });\n"
                + "                    return;\n"
                + "                }\n"
                + "                if (\"/async-dispatch-done\".equals(path)) {\n"
                + "                    byte[] ok = \"dispatched-ok\".getBytes(StandardCharsets.UTF_8);\n"
                + "                    resp.setContentType(\"text/plain\");\n"
                + "                    resp.setContentLength(ok.length);\n"
                + "                    resp.getOutputStream().write(ok);\n"
                + "                    resp.flushBuffer();\n"
                + "                    return;\n"
                + "                }\n"
                + "                if (\"/async-after-complete\".equals(path)) {\n"
                + "                    final AsyncContext ac = req.startAsync();\n"
                + "                    ac.start(() -> {\n"
                + "                        try {\n"
                + "                            byte[] ok = \"ok\".getBytes(StandardCharsets.UTF_8);\n"
                + "                            HttpServletResponse ar = (HttpServletResponse) ac.getResponse();\n"
                + "                            ar.setContentType(\"text/plain\");\n"
                + "                            ar.setContentLength(ok.length);\n"
                + "                            ar.getOutputStream().write(ok);\n"
                + "                            ar.flushBuffer();\n"
                + "                        } catch (IOException ignored) {\n"
                + "                        } finally {\n"
                + "                            ac.complete();\n"
                + "                        }\n"
                + "                        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                        JakartaAsyncTail.ran();\n"
                + "                    });\n"
                + "                    return;\n"
                + "                }\n"
                + "                if (\"/escape-immediate\".equals(path)) {\n"
                + "                    ThreadPool.executeImmediately(server.getThreadPool(), () -> JakartaAsyncTail.ran());\n"
                + "                }\n"
                + "                if (\"/escape-qtp-reflect\".equals(path)) {\n"
                + "                    try {\n"
                + "                        Object qtp = server.getThreadPool();\n"
                + "                        java.lang.reflect.Method m = qtp.getClass().getMethod(\"execute\", Runnable.class);\n"
                + "                        m.invoke(qtp, (Runnable) () -> {\n"
                + "                            try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                            JakartaAsyncTail.ran();\n"
                + "                        });\n"
                + "                    } catch (Exception e) { throw new IOException(e); }\n"
                + "                }\n"
                + "                if (\"/escape-sched-reflect\".equals(path)) {\n"
                + "                    try {\n"
                + "                        Object sched = ((ServerConnector) server.getConnectors()[0]).getScheduler();\n"
                + "                        java.lang.reflect.Method m = sched.getClass().getMethod(\"schedule\", Runnable.class, long.class, java.util.concurrent.TimeUnit.class);\n"
                + "                        m.invoke(sched, (Runnable) () -> JakartaAsyncTail.ran(), Long.valueOf(ms), java.util.concurrent.TimeUnit.MILLISECONDS);\n"
                + "                    } catch (Exception e) { throw new IOException(e); }\n"
                + "                }\n"
                + "                if (\"/escape-qtp-lib\".equals(path)) {\n"
                + "                    com.thirdparty.LibHandOff.execQtp((org.eclipse.jetty.util.thread.QueuedThreadPool) server.getThreadPool(), () -> {\n"
                + "                        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                        JakartaAsyncTail.ran();\n"
                + "                    });\n"
                + "                }\n"
                + "                if (\"/escape-sched-lib\".equals(path)) {\n"
                + "                    com.thirdparty.LibHandOff.sched(((ServerConnector) server.getConnectors()[0]).getScheduler(), () -> JakartaAsyncTail.ran(), ms);\n"
                + "                }\n"
                + "                if (\"/escape-sched-duration-lib\".equals(path)) {\n"
                + "                    com.thirdparty.LibHandOff.schedDuration(((ServerConnector) server.getConnectors()[0]).getScheduler(), () -> JakartaAsyncTail.ran(), ms);\n"
                + "                }\n"
                + "                if (\"/escape-server-context-lib\".equals(path)) {\n"
                + "                    com.thirdparty.LibHandOff.execContext(server.getContext(), () -> {\n"
                + "                        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                        JakartaAsyncTail.ran();\n"
                + "                    });\n"
                + "                }\n"
                + "                if (\"/escape-cyclic-timeout\".equals(path)) {\n"
                + "                    new org.eclipse.jetty.io.CyclicTimeout(((ServerConnector) server.getConnectors()[0]).getScheduler()) {\n"
                + "                        @Override public void onTimeoutExpired() { JakartaAsyncTail.ran(); }\n"
                + "                    }.schedule(ms, java.util.concurrent.TimeUnit.MILLISECONDS);\n"
                + "                }\n"
                + "                if (\"/escape-cyclic-timeouts\".equals(path)) {\n"
                + "                    final long expNano = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(ms);\n"
                + "                    org.eclipse.jetty.io.CyclicTimeouts.Expirable exp = () -> expNano;\n"
                + "                    new org.eclipse.jetty.io.CyclicTimeouts<org.eclipse.jetty.io.CyclicTimeouts.Expirable>(((ServerConnector) server.getConnectors()[0]).getScheduler()) {\n"
                + "                        @Override protected java.util.Iterator<org.eclipse.jetty.io.CyclicTimeouts.Expirable> iterator() { return java.util.Collections.singleton(exp).iterator(); }\n"
                + "                        @Override protected boolean onExpired(org.eclipse.jetty.io.CyclicTimeouts.Expirable e) { JakartaAsyncTail.ran(); return true; }\n"
                + "                    }.schedule(exp);\n"
                + "                }\n"
                + "                if (\"/escape-idle-timeout\".equals(path)) {\n"
                + "                    org.eclipse.jetty.io.IdleTimeout it = new org.eclipse.jetty.io.IdleTimeout(((ServerConnector) server.getConnectors()[0]).getScheduler()) {\n"
                + "                        @Override protected void onIdleExpired(java.util.concurrent.TimeoutException t) { JakartaAsyncTail.ran(); }\n"
                + "                        @Override public boolean isOpen() { return true; }\n"
                + "                    };\n"
                + "                    it.setIdleTimeout(ms);\n"
                + "                    it.onOpen();\n"
                + "                }\n"
                + "                if (\"/escape-socket-endpoint-idle\".equals(path)) {\n"
                + "                    final java.nio.channels.SocketChannel ch = java.nio.channels.SocketChannel.open();\n"
                + "                    final org.eclipse.jetty.io.SocketChannelEndPoint ep = new org.eclipse.jetty.io.SocketChannelEndPoint(ch, null, null,\n"
                + "                            ((ServerConnector) server.getConnectors()[0]).getScheduler());\n"
                + "                    ep.setConnection(new org.eclipse.jetty.io.AbstractConnection(ep, server.getThreadPool()) {\n"
                + "                        @Override public void onFillable() { }\n"
                + "                        @Override public boolean onIdleExpired(java.util.concurrent.TimeoutException t) {\n"
                + "                            JakartaAsyncTail.ran();\n"
                + "                            try { ch.close(); } catch (IOException ignored) { }\n"
                + "                            return false;\n"
                + "                        }\n"
                + "                    });\n"
                + "                    ep.setIdleTimeout(ms);\n"
                + "                }\n"
                + "                if (\"/escape-reserved-try\".equals(path)) {\n"
                + "                    org.eclipse.jetty.util.thread.ReservedThreadExecutor rte = ((org.eclipse.jetty.util.component.Container) server.getThreadPool())\n"
                + "                            .getBean(org.eclipse.jetty.util.thread.ReservedThreadExecutor.class);\n"
                + "                    rte.tryExecute(() -> {\n"
                + "                        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                        JakartaAsyncTail.ran();\n"
                + "                    });\n"
                + "                }\n"
                + "                byte[] body = \"ok\".getBytes(StandardCharsets.UTF_8);\n"
                + "                resp.setContentType(\"text/plain\");\n"
                + "                resp.setContentLength(body.length);\n"
                + "                resp.getOutputStream().write(body);\n"
                + "                resp.flushBuffer();\n"
                + "            }\n"
                + "        });\n"
                + "        h.setAsyncSupported(true);\n"
                + "        ctx.addServlet(h, \"/*\");\n"
                + "        server.setHandler(ctx);\n"
                + "        server.start();\n"
                + "        System.out.println(\"PORT \" + ((ServerConnector) server.getConnectors()[0]).getLocalPort());\n"
                + "        System.out.flush();\n"
                + "        while (System.in.read() >= 0) { }\n"
                + "        server.stop();\n"
                + "        System.exit(0);\n"
                + "    }\n"
                + "}\n";
    }

    private static String buildJakartaUndertow23Source() {
        return "package org.example.jkut23;\n"
                + "import io.undertow.Undertow;\n"
                + "import io.undertow.servlet.Servlets;\n"
                + "import io.undertow.servlet.api.DeploymentManager;\n"
                + "import jakarta.servlet.AsyncContext;\n"
                + "import jakarta.servlet.http.HttpServlet;\n"
                + "import jakarta.servlet.http.HttpServletRequest;\n"
                + "import jakarta.servlet.http.HttpServletResponse;\n"
                + "import java.io.IOException;\n"
                + "import java.net.InetSocketAddress;\n"
                + "import java.nio.charset.StandardCharsets;\n"
                + "import java.util.concurrent.CountDownLatch;\n"
                + "import java.util.concurrent.TimeUnit;\n"
                + "import org.jboss.threads.EnhancedQueueExecutor;\n"
                + "import org.xnio.XnioWorker;\n"
                + "public final class JakartaUndertow23App {\n"
                + "    private static final java.util.concurrent.ExecutorService DEFERRED_POOL = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {\n"
                + "        Thread t = new Thread(r, \"ut23-deferred\"); t.setDaemon(true); return t;\n"
                + "    });\n"
                + "    private static volatile XnioWorker WORKER;\n"
                + "    public static final class S extends HttpServlet {\n"
                + "        @Override\n"
                + "        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {\n"
                + "            String path = req.getRequestURI();\n"
                + "            long ms = req.getParameter(\"ms\") == null ? 0L : Long.parseLong(req.getParameter(\"ms\"));\n"
                + "            if (\"/async-dispatch-callable\".equals(path)) {\n"
                + "                final AsyncContext ac = req.startAsync();\n"
                + "                ac.start(() -> {\n"
                + "                    try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                    ac.dispatch(\"/async-dispatch-done\");\n"
                + "                });\n"
                + "                return;\n"
                + "            }\n"
                + "            if (\"/async-dispatch-deferred\".equals(path)) {\n"
                + "                final AsyncContext ac = req.startAsync();\n"
                + "                DEFERRED_POOL.submit(() -> {\n"
                + "                    try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                    ac.dispatch(\"/async-dispatch-done\");\n"
                + "                });\n"
                + "                return;\n"
                + "            }\n"
                + "            if (\"/async-dispatch-done\".equals(path)) {\n"
                + "                byte[] ok = \"dispatched-ok\".getBytes(StandardCharsets.UTF_8);\n"
                + "                resp.setContentType(\"text/plain\");\n"
                + "                resp.setContentLength(ok.length);\n"
                + "                resp.getOutputStream().write(ok);\n"
                + "                resp.flushBuffer();\n"
                + "                return;\n"
                + "            }\n"
                + "            if (\"/async-after-complete\".equals(path)) {\n"
                + "                final AsyncContext ac = req.startAsync();\n"
                + "                ac.start(() -> {\n"
                + "                    try {\n"
                + "                        byte[] ok = \"ok\".getBytes(StandardCharsets.UTF_8);\n"
                + "                        HttpServletResponse ar = (HttpServletResponse) ac.getResponse();\n"
                + "                        ar.setContentType(\"text/plain\");\n"
                + "                        ar.setContentLength(ok.length);\n"
                + "                        ar.getOutputStream().write(ok);\n"
                + "                        ar.flushBuffer();\n"
                + "                    } catch (IOException ignored) {\n"
                + "                    } finally {\n"
                + "                        ac.complete();\n"
                + "                    }\n"
                + "                    try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                    JakartaAsyncTail.ran();\n"
                + "                });\n"
                + "                return;\n"
                + "            }\n"
                + "            if (\"/xnio-exec\".equals(path)) {\n"
                + "                WORKER.execute(() -> {\n"
                + "                    try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                    JakartaAsyncTail.ran();\n"
                + "                });\n"
                + "            }\n"
                + "            if (\"/session-expire\".equals(path)) {\n"
                + "                jakarta.servlet.http.HttpSession s = req.getSession(true);\n"
                + "                s.setMaxInactiveInterval(1);\n"
                + "                s.setAttribute(\"k\", \"v\");\n"
                + "            }\n"
                + "            if (\"/xnio-io-after\".equals(path)) {\n"
                + "                WORKER.getIoThread().executeAfter(() -> JakartaAsyncTail.ran(), ms, TimeUnit.MILLISECONDS);\n"
                + "            }\n"
                + "            if (\"/escape-io-exec-reflect\".equals(path)) {\n"
                + "                try {\n"
                + "                    Object io = WORKER.getIoThread();\n"
                + "                    java.lang.reflect.Method m = org.xnio.XnioIoThread.class.getMethod(\"execute\", Runnable.class);\n"
                + "                    m.invoke(io, (Runnable) () -> {\n"
                + "                        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                        JakartaAsyncTail.ran();\n"
                + "                    });\n"
                + "                } catch (Exception e) { throw new IOException(e); }\n"
                + "            }\n"
                + "            if (\"/escape-io-after-reflect\".equals(path)) {\n"
                + "                try {\n"
                + "                    Object io = WORKER.getIoThread();\n"
                + "                    java.lang.reflect.Method m = org.xnio.XnioIoThread.class.getMethod(\"executeAfter\", Runnable.class, long.class, TimeUnit.class);\n"
                + "                    m.invoke(io, (Runnable) () -> JakartaAsyncTail.ran(), Long.valueOf(ms), TimeUnit.MILLISECONDS);\n"
                + "                } catch (Exception e) { throw new IOException(e); }\n"
                + "            }\n"
                + "            if (\"/escape-io-exec-lib\".equals(path)) {\n"
                + "                com.thirdparty.LibHandOff.execIo(WORKER.getIoThread(), () -> {\n"
                + "                    try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                    JakartaAsyncTail.ran();\n"
                + "                });\n"
                + "            }\n"
                + "            if (\"/escape-io-after-lib\".equals(path)) {\n"
                + "                com.thirdparty.LibHandOff.afterIo(WORKER.getIoThread(), () -> JakartaAsyncTail.ran(), ms);\n"
                + "            }\n"
                + "            if (\"/escape-worker-utils-after-lib\".equals(path)) {\n"
                + "                com.thirdparty.LibHandOff.workerUtilsAfter(WORKER.getIoThread(), () -> JakartaAsyncTail.ran(), ms);\n"
                + "            }\n"
                + "            if (\"/escape-worker-utils-after\".equals(path)) {\n"
                + "                io.undertow.util.WorkerUtils.executeAfter(WORKER.getIoThread(), () -> JakartaAsyncTail.ran(), ms, TimeUnit.MILLISECONDS);\n"
                + "            }\n"
                + "            if (\"/escape-user-eqe\".equals(path)) {\n"
                + "                EnhancedQueueExecutor userEqe = new EnhancedQueueExecutor.Builder().setCorePoolSize(1).setMaximumPoolSize(1).build();\n"
                + "                CountDownLatch done = new CountDownLatch(1);\n"
                + "                userEqe.execute(() -> { JakartaAsyncTail.ran(); done.countDown(); });\n"
                + "                try { done.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }\n"
                + "                userEqe.shutdownNow();\n"
                + "            }\n"
                + "            byte[] body = \"ok\".getBytes(StandardCharsets.UTF_8);\n"
                + "            resp.setContentType(\"text/plain\");\n"
                + "            resp.setContentLength(body.length);\n"
                + "            resp.getOutputStream().write(body);\n"
                + "            resp.flushBuffer();\n"
                + "        }\n"
                + "    }\n"
                + "    public static void main(String[] args) throws Exception {\n"
                + "        DeploymentManager dm = Servlets.defaultContainer().addDeployment(\n"
                + "                Servlets.deployment().setClassLoader(JakartaUndertow23App.class.getClassLoader())\n"
                + "                        .setContextPath(\"/\").setDeploymentName(\"ut23\")\n"
                + "                        .addServlet(Servlets.servlet(\"ut23\", S.class).setAsyncSupported(true).addMapping(\"/*\")));\n"
                + "        dm.deploy();\n"
                + "        Undertow u = Undertow.builder().addHttpListener(0, \"127.0.0.1\").setHandler(dm.start()).build();\n"
                + "        u.start();\n"
                + "        WORKER = u.getWorker();\n"
                + "        if (args.length > 0 && \"boot-xnio-outside\".equals(args[0])) {\n"
                + "            CountDownLatch done = new CountDownLatch(1);\n"
                + "            WORKER.execute(() -> { JakartaAsyncTail.ran(); done.countDown(); });\n"
                + "            done.await(3, TimeUnit.SECONDS);\n"
                + "        }\n"
                + "        int port = ((InetSocketAddress) u.getListenerInfo().get(0).getAddress()).getPort();\n"
                + "        System.out.println(\"PORT \" + port);\n"
                + "        System.out.flush();\n"
                + "        while (System.in.read() >= 0) { }\n"
                + "        u.stop();\n"
                + "        System.exit(0);\n"
                + "    }\n"
                + "}\n";
    }

    @Test(timeout = 420000)
    public void forkedAppSubPoolsAndReflectiveStartupWorkersFailClosed() throws Exception {
        // Isolated forks in both prefix and index modes for app/library JDK pool
        // subclasses and reflective startup workers.
        String[][] cases = {
            {"app-tpe-sub-worker", "false"},
            {"app-tpe-sub-submit-worker", "false"},
            {"app-fjp-sub-worker", "false"},
            {"app-fjp-sub-inwindow", "true"},
            {"fjtask-worker", "false"},
            {"app-timer-sub-poller", "false"},
            {"app-timer-sub-inwindow", "false"},
            {"app-stpe-sub-poller", "false"},
            {"lib-fjp-sub", "true"},
            {"reflect-worker-startup", "false"},
        };
        for (boolean prefixMode : new boolean[] {true, false}) {
            for (String[] tc : cases) {
                String name = tc[0];
                boolean expectBaseTrue = Boolean.parseBoolean(tc[1]);
                try (ForkedApp app = startFork("sink-" + name, "80", prefixMode, false, null, null)) {
                    app.runHttpTest("sp/" + name + "-warm", "/clean");
                    if (expectBaseTrue) {
                        assertTrue("mode=" + (prefixMode ? "prefix" : "index") + " case=" + name
                                + " baseline must keep asyncExecutors=true: " + app.lastHello,
                                parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    } else {
                        assertFalse("mode=" + (prefixMode ? "prefix" : "index") + " case=" + name
                                + " startup worker/timer must latch asyncExecutors=false at boot: " + app.lastHello,
                                parseHello(app.lastHello).get("asyncExecutors").getAsBoolean());
                    }
                    String cov1 = app.runHttpTest("sp/" + name + "-w1", "/sink-" + name + "?ms=300");
                    boolean flagged = cov1.contains("\"contaminated\"") || cov1.contains("\"windowCut\":true");
                    boolean asyncOff = !parseHello(app.lastHello).get("asyncExecutors").getAsBoolean();
                    assertTrue("mode=" + (prefixMode ? "prefix" : "index") + " case=" + name
                            + " must fail closed at or before W1: W1=" + cov1 + " hello=" + app.lastHello,
                            flagged || asyncOff);
                }
            }
        }
    }

    private static JsonObject parseHello(String line) {
        assertNotNull("HELLO line must not be null", line);
        assertTrue("expected HELLO frame, got: " + line, line.startsWith("HELLO {"));
        return JsonParser.parseString(line.substring("HELLO ".length())).getAsJsonObject();
    }

    private ForkedApp startFork(String mode, String endWait, boolean externalJacocoPrefixMode,
            boolean asyncCallSitesOff, File wholeJarOverride, String extraClassDirs) throws Exception {
        File classes = tmp.newFolder();
        java.nio.file.Path serversDir = new File(AsyncHonestyApp.class.getProtectionDomain().getCodeSource()
                .getLocation().getPath()).toPath().resolve("org/example/servers");
        java.nio.file.Path dstServers = classes.toPath().resolve("org/example/servers");
        Files.createDirectories(dstServers);
        try (java.util.stream.Stream<java.nio.file.Path> entries = Files.list(serversDir)) {
            for (java.nio.file.Path p : (Iterable<java.nio.file.Path>) entries::iterator) {
                String fn = p.getFileName().toString();
                if (fn.endsWith(".class") && (fn.startsWith("AsyncHonestyApp")
                        || fn.equals("AsyncTail.class") || fn.equals("Tail.class"))) {
                    Files.copy(p, dstServers.resolve(fn));
                }
            }
        }

        ServerSocket collector = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        collector.setSoTimeout(60000);
        List<String> cmd = new ArrayList<>();
        cmd.add(new File(System.getProperty("java.home"), "bin/java").getPath());
        cmd.add("-Djava.io.tmpdir=" + tmp.newFolder().getPath());
        if (externalJacocoPrefixMode) {
            File jacocoJar = tmp.newFile("jacocoagent-" + System.nanoTime() + ".jar");
            AgentJar.extractTo(jacocoJar);
            cmd.add("-javaagent:" + jacocoJar.getPath() + "=includes=org.example.*,output=none");
        }
        cmd.add("-javaagent:" + sdkJar().getPath());

        List<String> cp = new ArrayList<>();
        if (wholeJarOverride != null) {
            cp.add(wholeJarOverride.getAbsolutePath());
        }
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            cp.add(new File(entry).getAbsolutePath());
        }
        cmd.add("-cp");
        cmd.add(String.join(File.pathSeparator, cp));
        if (wholeJarOverride != null) {
            // Launch directly with -jar would omit test classpath; simulate whole-jar by passing
            // KEPLOY_JAVA_CLASS_DIRS unset and working dir without target/classes while
            // sun.java.command points to wholeJarOverride via a separate class? Instead, pass
            // wholeJarOverride as the single classpath jar via -cp would miss AsyncHonestyApp,
            // so pass KEPLOY_JAVA_CLASS_DIRS unset AND a custom main? Even cleaner: run with
            // -cp <wholeJar>:<testCP> and no KEPLOY_JAVA_CLASS_DIRS, and have wholeJar contain
            // the main class! Wait: AsyncHonestyApp needs only JDK classes in "whole-jar" mode!
            cmd.set(cmd.size() - 1, wholeJarOverride.getAbsolutePath() + File.pathSeparator
                    + String.join(File.pathSeparator, cp));
        }
        cmd.add(AsyncHonestyApp.class.getName());
        cmd.add(mode);

        File log = tmp.newFile("fork-" + mode + "-" + System.nanoTime() + ".log");
        ProcessBuilder pb = new ProcessBuilder(cmd)
                .directory(tmp.newFolder())
                .redirectErrorStream(true)
                .redirectOutput(log);
        Map<String, String> env = pb.environment();
        env.keySet().removeIf(k -> k.startsWith("KEPLOY_") || k.equals("JAVA_TOOL_OPTIONS")
                || k.equals("JDK_JAVA_OPTIONS") || k.equals("_JAVA_OPTIONS"));
        if (!externalJacocoPrefixMode && wholeJarOverride == null) {
            env.put("KEPLOY_JAVA_CLASS_DIRS", extraClassDirs != null ? extraClassDirs : classes.getPath());
        }
        if (wholeJarOverride != null) {
            // Point KEPLOY_JAVA_CLASS_DIRS to a non-existent dir AND run from wholeJar
            // so AppClasses.derive fails (main class not in jar's own package) and
            // CoverageIndex falls back to whole-jar/classpath (appOnly=false)!
            env.put("KEPLOY_JAVA_CLASS_DIRS", new File(tmp.getRoot(), "nonexistent-dir").getPath());
            // Use a launcher class name that AppClasses treats as a known framework launcher
            // by running org.springframework.boot.loader? Even simpler: override sun.java.command
            // by running a jar whose main is in default/unknown launcher or with -D!
            // Actually: for wholeJarOverride, let's put a launcher class in wholeJarOverride and run `-jar`!
            cmd.clear();
            cmd.add(new File(System.getProperty("java.home"), "bin/java").getPath());
            cmd.add("-Djava.io.tmpdir=" + tmp.newFolder().getPath());
            cmd.add("-javaagent:" + sdkJar().getPath());
            cmd.add("-cp");
            cmd.add(String.join(File.pathSeparator, cp));
            // Force AppClasses.derive failure using a known launcher class name? No, run -jar wholeJar
            // with keploy-sdk on boot/agent classpath!
            File shadedJar = buildWholeJarLauncher(wholeJarOverride);
            cmd.clear();
            cmd.add(new File(System.getProperty("java.home"), "bin/java").getPath());
            cmd.add("-Djava.io.tmpdir=" + tmp.newFolder().getPath());
            cmd.add("-javaagent:" + sdkJarWithClasses().getPath());
            cmd.add("-jar");
            cmd.add(shadedJar.getPath());
            pb.command(cmd);
            env.remove("KEPLOY_JAVA_CLASS_DIRS");
        }
        env.put("KEPLOY_COVERAGE_ENDPOINT", "127.0.0.1:" + collector.getLocalPort());
        env.put("KEPLOY_JAVA_DEDUP_WARMUP_DISABLED", "true");
        env.put("KEPLOY_JAVA_END_WAIT_MS", endWait);
        env.put("KEPLOY_DEDUP_POD_UID", "pod-uid-1");
        env.put("KEPLOY_DEDUP_POD_NAME", "pod-name-1");
        env.put("KEPLOY_DEDUP_SESSION_ID", "session-1");
        if (asyncCallSitesOff) {
            env.put("KEPLOY_JAVA_ASYNC_CALLSITES", "off");
        }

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

    // Builds an executable jar whose Main-Class is in the default package (no
    // package root -> AppClasses.derive fails, CoverageIndex falls back to
    // whole-jar with appOnly=false).
    private File buildWholeJarLauncher(File outJar) throws IOException {
        org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
        cw.visit(org.objectweb.asm.Opcodes.V1_8, org.objectweb.asm.Opcodes.ACC_PUBLIC, "RootMain",
                null, "java/lang/Object", null);
        org.objectweb.asm.MethodVisitor mv = cw.visitMethod(
                org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_STATIC,
                "main", "([Ljava/lang/String;)V", null, new String[] {"java/lang/Exception"});
        mv.visitCode();
        mv.visitFieldInsn(org.objectweb.asm.Opcodes.GETSTATIC, "java/lang/System", "out", "Ljava/io/PrintStream;");
        mv.visitLdcInsn("PORT 0");
        mv.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKEVIRTUAL, "java/io/PrintStream", "println",
                "(Ljava/lang/String;)V", false);
        mv.visitFieldInsn(org.objectweb.asm.Opcodes.GETSTATIC, "java/lang/System", "in", "Ljava/io/InputStream;");
        mv.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKEVIRTUAL, "java/io/InputStream", "read", "()I", false);
        mv.visitInsn(org.objectweb.asm.Opcodes.POP);
        mv.visitInsn(org.objectweb.asm.Opcodes.RETURN);
        mv.visitMaxs(2, 1);
        mv.visitEnd();
        cw.visitEnd();

        Manifest mf = new Manifest();
        mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        mf.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "RootMain");
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(outJar), mf)) {
            jos.putNextEntry(new ZipEntry("RootMain.class"));
            jos.write(cw.toByteArray());
            jos.closeEntry();
            jos.putNextEntry(new ZipEntry("META-INF/maven/com.thirdparty/dummy1/pom.properties"));
            jos.write("groupId=com.thirdparty\nartifactId=dummy1\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new ZipEntry("META-INF/maven/org.other/dummy2/pom.properties"));
            jos.write("groupId=org.other\nartifactId=dummy2\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return outJar;
    }

    private File sdkJarWithClasses() throws IOException {
        File jar = tmp.newFile("keploy-sdk-cp-" + System.nanoTime() + ".jar");
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", KeployDedupAgent.class.getName());
        manifest.getMainAttributes().putValue("Can-Retransform-Classes", "true");
        StringBuilder cp = new StringBuilder();
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            if (cp.length() > 0) {
                cp.append(' ');
            }
            cp.append(new File(entry).toURI().toASCIIString());
        }
        manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, cp.toString());
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar), manifest)) {
            out.putNextEntry(new ZipEntry("META-INF/keploy-test"));
            out.closeEntry();
        }
        return jar;
    }

    private File sdkJar() throws IOException {
        File jar = tmp.newFile("keploy-sdk-" + System.nanoTime() + ".jar");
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

    private static final class ForkedApp implements AutoCloseable {
        final Process proc;
        final File log;
        final ServerSocket collector;
        Socket sdk;
        BufferedReader in;
        OutputStream out;
        final int port;
        final String initialHello;
        String lastHello;

        ForkedApp(Process proc, File log, ServerSocket collector, Socket sdk,
                BufferedReader in, OutputStream out, int port, String initialHello) {
            this.proc = proc;
            this.log = log;
            this.collector = collector;
            this.sdk = sdk;
            this.in = in;
            this.out = out;
            this.port = port;
            this.initialHello = initialHello;
            this.lastHello = initialHello;
        }

        String reconnectAndReadHello() throws IOException {
            try {
                sdk.close();
            } catch (IOException ignored) {
            }
            Socket next = collector.accept();
            next.setSoTimeout(60000);
            this.sdk = next;
            this.in = new BufferedReader(new InputStreamReader(next.getInputStream(), StandardCharsets.UTF_8));
            this.out = next.getOutputStream();
            String hello = this.in.readLine();
            this.lastHello = hello;
            return hello;
        }

        String runHttpTest(String testId, String path) throws IOException {
            return runHttpTest(testId, path, "ok");
        }

        String runHttpTest(String testId, String path, String expectedBody) throws IOException {
            send("START " + testId);
            String ack = nextNonHello();
            assertEquals("ACK", ack);
            assertEquals(expectedBody, httpGet(port, path));
            send("END " + testId);
            String cov = nextNonHello();
            assertTrue("expected COV, got: " + cov, cov != null && cov.startsWith("COV "));
            String line;
            while (!(line = nextNonHello()).equals("ACK")) {
                assertTrue(line, line.startsWith("CLASSES ") || line.startsWith("MANIFEST "));
            }
            return cov.substring("COV ".length());
        }

        String runKafkaTest(String testId) throws IOException {
            send("START " + testId);
            assertEquals("ACK", nextNonHello());
            try (Socket cmd = new Socket(InetAddress.getLoopbackAddress(), port)) {
                cmd.setSoTimeout(30000);
                cmd.getOutputStream().write("fire\n".getBytes(StandardCharsets.UTF_8));
                cmd.getOutputStream().flush();
                BufferedReader cmdIn = new BufferedReader(
                        new InputStreamReader(cmd.getInputStream(), StandardCharsets.UTF_8));
                assertEquals("DONE", cmdIn.readLine());
            }
            send("END " + testId);
            String cov = nextNonHello();
            assertTrue("expected COV, got: " + cov, cov != null && cov.startsWith("COV "));
            String line;
            while (!(line = nextNonHello()).equals("ACK")) {
                assertTrue(line, line.startsWith("CLASSES ") || line.startsWith("MANIFEST "));
            }
            return cov.substring("COV ".length());
        }

        private String nextNonHello() throws IOException {
            String line = in.readLine();
            while (line != null && line.startsWith("HELLO ")) {
                lastHello = line;
                line = in.readLine();
            }
            return line;
        }

        private void send(String cmd) throws IOException {
            out.write((cmd + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        @Override
        public void close() throws Exception {
            try { sdk.close(); } catch (IOException ignored) { }
            try { collector.close(); } catch (IOException ignored) { }
            try { proc.getOutputStream().close(); } catch (IOException ignored) { }
            if (!proc.waitFor(30, TimeUnit.SECONDS)) {
                proc.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
        }
    }
}

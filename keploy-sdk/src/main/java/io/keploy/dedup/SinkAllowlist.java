package io.keploy.dedup;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Explicit, closed, exact-class allowlist for JDK concurrency sinks hooked via
 * {@code io.keploy.dedup.bootstrap.KeploySinkBridge}.
 *
 * <p>No package wildcards or prefixes are used. A sink invocation keeps
 * {@code asyncExecutors=true} ONLY if:
 * <ol>
 *   <li>it carries proven {@link RequestGate} tracking ({@code RequestGate.Hand}
 *       or active {@code TRACKED_DISPATCH_DEPTH}),</li>
 *   <li>it is Keploy's own agent-internal thread/pool,</li>
 *   <li>it is a reviewed JVM/JDK bootstrap housekeeping class that never runs
 *       user callbacks,</li>
 *   <li>it is an explicitly reviewed HTTP server request-hosting worker pool
 *       (Tomcat, Jetty, Undertow/XNIO) whose requests enter a hooked
 *       {@link ServerEntries} entry (and whose {@code AsyncContext.start}
 *       dispatches enter {@link RequestGate#handAsyncContext}), or a
 *       {@link JobGate}-hooked Quartz/Spring {@code @Scheduled} scheduler, or</li>
 *   <li>it is a reviewed infrastructure class verified from its JAR source
 *       never to execute an application-supplied Runnable, lambda, or listener.</li>
 * </ol>
 * Everything else fails closed.
 */
final class SinkAllowlist {

    static final boolean AUDIT = "1".equals(System.getenv("KEPLOY_JAVA_SINK_AUDIT"))
            || "true".equalsIgnoreCase(System.getenv("KEPLOY_JAVA_SINK_AUDIT"))
            || "true".equalsIgnoreCase(System.getProperty("keploy.java.sink.audit"));

    // Exact JVM/JDK internal Thread subclasses (bootstrap/platform CL only).
    // Every class below is a closed JDK runtime daemon/housekeeping thread that
    // never runs arbitrary unhooked application Runnables directly:
    static final Set<String> JVM_INTERNAL_THREAD_CLASSES = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList(
                    // OpenJDK java.base/java/lang/ref/Reference.java (ReferenceHandler):
                    // processes JVM GC ReferenceQueue pending list.
                    "java.lang.ref.Reference$ReferenceHandler",
                    // OpenJDK java.base/java/lang/ref/Finalizer.java (FinalizerThread):
                    // runs JVM GC finalize() queue.
                    "java.lang.ref.Finalizer$FinalizerThread",
                    // OpenJDK java.base/jdk/internal/ref/CleanerImpl.java &
                    // jdk/internal/misc/InnocuousThread.java (JDK 9+) /
                    // sun/misc/InnocuousThread.java (JDK 8): Cleaner & innocuous daemon threads.
                    "jdk.internal.ref.CleanerImpl$InnocuousThread",
                    "jdk.internal.misc.InnocuousThread",
                    "sun.misc.InnocuousThread",
                    // OpenJDK 21 java.base/jdk/internal/misc/CarrierThread.java:
                    // VirtualThread DEFAULT_SCHEDULER carrier thread (every VirtualThread.start
                    // is independently audited at onVirtualThreadStart).
                    "jdk.internal.misc.CarrierThread",
                    // OpenJDK java.logging/java/util/logging/LogManager.java (Cleaner):
                    // JVM shutdown hook resetting java.util.logging handlers.
                    "java.util.logging.LogManager$Cleaner"
            )));

    // Exact JVM/JDK internal callers that spawn housekeeping Threads (bootstrap/platform CL only).
    // Note: sun.nio.ch.AsynchronousChannelGroupImpl is intentionally ABSENT because
    // it executes user CompletionHandler callbacks.
    static final Set<String> JVM_INTERNAL_CALLER_CLASSES = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList(
                    // OpenJDK java.base/java/lang/ApplicationShutdownHooks.java (runHooks):
                    // starts registered Runtime shutdown hooks during JVM exit.
                    "java.lang.ApplicationShutdownHooks",
                    // OpenJDK java.base/java/lang/ProcessHandleImpl.java, ProcessImpl.java,
                    // UNIXProcess.java: OS child-process reaper thread (waitpid loop only).
                    "java.lang.ProcessHandleImpl",
                    "java.lang.ProcessImpl",
                    "java.lang.UNIXProcess",
                    // OpenJDK java.base/jdk/internal/ref/CleanerImpl.java, CleanerFactory.java,
                    // java/lang/ref/Cleaner.java, sun/misc/Cleaner.java: PhantomReference cleaners.
                    "jdk.internal.ref.CleanerImpl",
                    "jdk.internal.ref.CleanerFactory",
                    "sun.misc.Cleaner",
                    "java.lang.ref.Cleaner",
                    // OpenJDK java.logging/java/util/logging/LogManager.java: logging shutdown cleaner.
                    "java.util.logging.LogManager",
                    // OpenJDK java.base/sun/net/www/http/KeepAliveCache.java (JDK 8 uses anonymous
                    // PrivilegedAction KeepAliveCache$1): idle HTTP keep-alive socket eviction timer.
                    "sun.net.www.http.KeepAliveCache",
                    "sun.net.www.http.KeepAliveCache$1",
                    // OpenJDK 21 java.base/java/lang/VirtualThread.java &
                    // java/util/concurrent/DelayScheduler.java: VirtualThread carrier/unparker internals.
                    "java.lang.VirtualThread",
                    "java.util.concurrent.DelayScheduler",
                    // OpenJDK java.base/jdk/internal/misc/Signal.java (JDK 9+) /
                    // sun/misc/Signal.java (JDK 8): OS signal dispatcher (SIGTERM handler).
                    "jdk.internal.misc.Signal",
                    "sun.misc.Signal"
            )));

    // Exact reviewed HTTP server request-hosting worker Thread subclasses
    // (requests on these threads enter hooked CoyoteAdapter / HttpChannel / Connectors,
    // and AsyncContext.start dispatches enter RequestGate.handAsyncContext).
    // Note: org.jboss.threads.JBossThread is intentionally ABSENT because generic
    // EnhancedQueueExecutor/WildFly managed pools also spawn JBossThread workers.
    static final Set<String> SERVER_WORKER_THREAD_CLASSES = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList(
                    // Apache Tomcat 9.0.121 / 11.0.27 (org/apache/tomcat/util/threads/TaskThread.java):
                    // Tomcat connector & container utility threads.
                    "org.apache.tomcat.util.threads.TaskThread",
                    // Apache Tomcat (org/apache/catalina/startup/Catalina.java): shutdown hook thread.
                    "org.apache.catalina.startup.Catalina$CatalinaShutdownHook",
                    // Apache Tomcat JULI (org/apache/juli/ClassLoaderLogManager.java): log cleaner.
                    "org.apache.juli.ClassLoaderLogManager$Cleaner",
                    // Eclipse Jetty 9.4.57 (org/eclipse/jetty/util/thread/ShutdownThread.java): lifecycle shutdown.
                    "org.eclipse.jetty.util.thread.ShutdownThread",
                    // XNIO 3.8.x (org/xnio/nio/WorkerThread.java): Undertow I/O selector threads.
                    "org.xnio.nio.WorkerThread",
                    // Quartz 2.3.2 (org/quartz/simpl/SimpleThreadPool.java, QuartzSchedulerThread.java):
                    // JobGate-hooked via JobRunShell.run.
                    "org.quartz.simpl.SimpleThreadPool$WorkerThread",
                    "org.quartz.core.QuartzSchedulerThread"
            )));

    // Exact reviewed HTTP server request-hosting classes that start plain java.lang.Thread
    // instances (acceptors, pollers, request-hosting worker growth, container background).
    static final Set<String> SERVER_THREAD_START_CALLERS = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList(
                    // Apache Tomcat 9.0.121 / 11.0.27 (AbstractEndpoint, NioEndpoint, Nio2Endpoint,
                    // AprEndpoint, ThreadPoolExecutor, ScheduledThreadPoolExecutor, StandardServer,
                    // ContainerBase, Catalina, AsyncFileHandler): request dispatch enters CoyoteAdapter.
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
                    // Eclipse Jetty 9.4.57 (QueuedThreadPool, ScheduledExecutorScheduler,
                    // ExecutorThreadPool, TimerScheduler): request dispatch enters HttpChannel.
                    "org.eclipse.jetty.util.thread.QueuedThreadPool",
                    "org.eclipse.jetty.util.thread.ScheduledExecutorScheduler",
                    "org.eclipse.jetty.util.thread.ExecutorThreadPool",
                    "org.eclipse.jetty.util.thread.TimerScheduler",
                    // XNIO 3.8.x (NioXnioWorker, XnioWorker): Undertow request dispatch enters Connectors.
                    "org.xnio.nio.NioXnioWorker",
                    "org.xnio.XnioWorker",
                    // Quartz 2.3.2 (SimpleThreadPool, QuartzScheduler): JobGate-hooked via JobRunShell.run.
                    "org.quartz.simpl.SimpleThreadPool",
                    "org.quartz.core.QuartzScheduler"
            )));

    // Exact reviewed HTTP server request-hosting classes that dispatch onto
    // ThreadPoolExecutor / ScheduledThreadPoolExecutor for server I/O or
    // maintenance (requests enter hooked CoyoteAdapter / HttpChannel / Connectors).
    static final Set<String> SERVER_POOL_CALLERS = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList(
                    // Apache Tomcat 9.0.121 / 11.0.27: connector I/O & ScheduledThreadPoolExecutor.java:45-120
                    // delegates Tomcat container maintenance tasks to its internal ScheduledExecutorService.
                    "org.apache.tomcat.util.net.AbstractEndpoint",
                    "org.apache.tomcat.util.net.NioEndpoint",
                    "org.apache.tomcat.util.net.Nio2Endpoint",
                    "org.apache.tomcat.util.net.AprEndpoint",
                    "org.apache.tomcat.util.threads.ScheduledThreadPoolExecutor",
                    "org.apache.catalina.core.StandardServer",
                    "org.apache.catalina.core.ContainerBase",
                    // Eclipse Jetty 9.4.57: internal idle-timeout & connector executor dispatch.
                    "org.eclipse.jetty.util.thread.ScheduledExecutorScheduler",
                    "org.eclipse.jetty.util.thread.ExecutorThreadPool",
                    // XNIO 3.8.x: Undertow worker dispatch into Connectors.
                    "org.xnio.XnioWorker"
            )));

    // Exact reviewed HTTP server request-hosting ThreadPoolExecutor / STPE subclasses.
    // Note: org.xnio.XnioWorker$DefaultThreadPoolExecutor and
    // org.jboss.threads.ManagedThreadPoolExecutor are intentionally ABSENT because
    // they can execute arbitrary user Runnables without entering a hooked entry.
    static final Set<String> SERVER_POOL_CLASSES = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList(
                    // Apache Tomcat 9.0.121 / 11.0.27 (org/apache/tomcat/util/threads/*):
                    // connector request pool (CoyoteAdapter) & async JULI file logger.
                    "org.apache.tomcat.util.threads.ThreadPoolExecutor",
                    "org.apache.tomcat.util.threads.ScheduledThreadPoolExecutor",
                    "org.apache.juli.AsyncFileHandler$LoggerExecutorService"
            )));

    // Exact reviewed server or JobGate-hooked task classes that never execute
    // arbitrary unhooked application callbacks.
    // Note: Spring's generic wrappers DelegatingErrorHandlingRunnable and
    // ReschedulingRunnable are intentionally ABSENT because they can wrap
    // arbitrary unhooked user Runnables.
    static final Set<String> SERVER_TASK_CLASSES = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList(
                    // Apache Tomcat 9.0.121 / 11.0.27: container maintenance & NIO socket processors.
                    "org.apache.catalina.core.ContainerBase$ContainerBackgroundProcessorMonitor",
                    "org.apache.catalina.core.StandardServer$1",
                    "org.apache.catalina.util.TimeBucketCounterBase$MaintenanceMonitor",
                    "org.apache.catalina.util.TimeBucketCounter$MaintenanceMonitor",
                    "org.apache.tomcat.util.net.NioEndpoint$SocketProcessor",
                    "org.apache.tomcat.util.net.Nio2Endpoint$SocketProcessor",
                    // Eclipse Jetty 9.4.57: internal idle-timeout scheduled task.
                    "org.eclipse.jetty.util.thread.ScheduledExecutorScheduler$ScheduledFutureTask",
                    "org.eclipse.jetty.io.IdleTimeout$1",
                    // Spring 5.3.39 / 6.2.12 (ScheduledMethodRunnable.java): directly hooked into JobGate.
                    "org.springframework.scheduling.support.ScheduledMethodRunnable"
            )));

    // Exact zero-app-callback infrastructure classes measured on Spring PetClinic
    // (each entry carries an exact library version + class/method/source-line
    // citation verified from the dependency JAR proving no user Runnable,
    // lambda, or listener executes on it; exact class names only, no prefixes).
    static final Set<String> INFRA_THREAD_CALLERS = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList(
                    // HikariCP 7.1.0 (HikariPool.java:90-132): private addConnectionExecutor,
                    // closeConnectionExecutor, and houseKeepingExecutorService spawn internal
                    // housekeeper/connection-adder/connection-closer threads only.
                    "com.zaxxer.hikari.pool.HikariPool",
                    // MySQL Connector/J 26.10.0 (AbandonedConnectionCleanupThread.java:83-105):
                    // private cleanupThreadExecutorService polls ReferenceQueue<MysqlConnection>
                    // to close leaked sockets; never runs user callbacks.
                    "com.mysql.cj.jdbc.AbandonedConnectionCleanupThread",
                    // PostgreSQL JDBC 42.6.x-42.7.9 (LazyCleaner.java:38-169) and
                    // 42.7.10+ (LazyCleanerImpl.java:175-235): singleton driver-internal
                    // "PostgreSQL-JDBC-Cleaner" ReferenceQueue cleanup for leaked
                    // connections/timers. Allowed by caller class only (assuming apps do
                    // not register user callbacks on pgjdbc's public LazyCleaner.register).
                    "org.postgresql.util.LazyCleaner",
                    "org.postgresql.util.LazyCleanerImpl",
                    // PostgreSQL JDBC 42.7.4 (SharedTimer.java:47-73): creates driver-internal
                    // "PostgreSQL-JDBC-SharedTimer-N" daemon Timer thread used only for statement
                    // query-timeout cancellation (Timer.schedule remains gated in isAllowlistedTimerSched).
                    "org.postgresql.util.SharedTimer",
                    // H2 2.5.252 (MathUtils.java:65-122): getSecureRandom() spawns one
                    // "Generate Seed" daemon thread calling SecureRandom.generateSeed().
                    "org.h2.util.MathUtils",
                    // Spring Boot AutoConfigure 4.2.0 (OnClassCondition.java:141-166):
                    // ThreadedOutcomesResolver evaluates @ConditionalOnClass checks on a
                    // startup thread joined in resolveOutcomes(); never runs user callbacks.
                    "org.springframework.boot.autoconfigure.condition.OnClassCondition$ThreadedOutcomesResolver",
                    // Spring Boot AutoConfigure 3.4.5 (BackgroundPreinitializer.java:55-120):
                    // Spring Boot 3.x counterpart of BackgroundPreinitializingApplicationListener;
                    // spawns one "background-preinit" startup thread warming built-in framework
                    // initializers and joined on ApplicationReadyEvent/ApplicationFailedEvent.
                    "org.springframework.boot.autoconfigure.BackgroundPreinitializer",
                    // Spring Boot AutoConfigure 4.2.0
                    // (BackgroundPreinitializingApplicationListener.java:70-98): spawns one
                    // "background-preinit" startup thread warming built-in framework
                    // initializers and joined before startup finishes; never runs user tasks.
                    "org.springframework.boot.autoconfigure.preinitialize.BackgroundPreinitializingApplicationListener",
                    // Spring Boot Jetty 3.4.5 (GracefulShutdown.java:50-75) & 4.x counterpart:
                    // spawns one "jetty-shutdown" thread closing Jetty connectors on shutdown.
                    "org.springframework.boot.jetty.GracefulShutdown",
                    "org.springframework.boot.web.embedded.jetty.GracefulShutdown",
                    // Spring Boot Tomcat 4.2.0 (TomcatWebServer.java:102-141): spawns one
                    // non-daemon "container-0" await thread calling Tomcat.getServer().await().
                    "org.springframework.boot.tomcat.TomcatWebServer",
                    // Spring Boot Tomcat 4.2.0 (GracefulShutdown.java:42-69): spawns one
                    // "tomcat-shutdown" thread closing Tomcat connectors on shutdown.
                    "org.springframework.boot.tomcat.GracefulShutdown",
                    // Spring Boot 2/3 equivalent package for TomcatWebServer / GracefulShutdown.
                    "org.springframework.boot.web.embedded.tomcat.TomcatWebServer",
                    "org.springframework.boot.web.embedded.tomcat.GracefulShutdown",
                    // Logback Core 1.2.x (ch/qos/logback/core/AsyncAppenderBase.java:start):
                    // Dropwizard's default async logging wrapper spawns its single internal
                    // AsyncAppenderBase$Worker daemon thread draining blockingQueue of logging
                    // events into aai.appendLoopOnAppenders only. Gated at runtime in
                    // isAllowlistedThreadStartCaller via ServerEntries.noteLogbackAsyncAppenderAndCheckSafe()
                    // so any app-included Logback appender/encoder/layout/converter/filter fails closed.
                    "ch.qos.logback.core.AsyncAppenderBase"
            )));

    static final Set<String> INFRA_POOL_CALLERS = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList(
                    // HikariCP 7.1.0 (HikariPool.java:90-132): dispatches only private
                    // HouseKeeper, PoolEntryCreator, and closeConnection tasks.
                    "com.zaxxer.hikari.pool.HikariPool",
                    // MySQL Connector/J 26.10.0 (AbandonedConnectionCleanupThread.java:83-105):
                    // submits only its own singleton ReferenceQueue cleanup Runnable.
                    "com.mysql.cj.jdbc.AbandonedConnectionCleanupThread"
            )));

    static final Set<String> INFRA_TASK_CLASSES = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList(
                    // MySQL Connector/J 26.10.0 (AbandonedConnectionCleanupThread.java:83-105).
                    "com.mysql.cj.jdbc.AbandonedConnectionCleanupThread"
            )));

    // Reflective JDK 9+ StackWalker handle so caller lookup walks only top frames
    // lazily without materializing a full StackTraceElement[]; falls back cleanly
    // to Thread.getStackTrace() on JDK 8 while compiling with --release 8.
    private static final Object STACK_WALKER;
    private static final Method STACK_WALKER_WALK;
    private static final Method STACK_FRAME_GET_CLASS_NAME;
    private static final Method STACK_FRAME_GET_METHOD_NAME;

    static {
        Object walker = null;
        Method walkMethod = null;
        Method getClassNameMethod = null;
        Method getMethodNameMethod = null;
        try {
            Class<?> swClass = Class.forName("java.lang.StackWalker");
            Class<?> sfClass = Class.forName("java.lang.StackWalker$StackFrame");
            Class<?> optClass = Class.forName("java.lang.StackWalker$Option");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object showReflect = Enum.valueOf((Class<? extends Enum>) optClass, "SHOW_REFLECT_FRAMES");
            Method getInstance = swClass.getMethod("getInstance", optClass);
            walker = getInstance.invoke(null, showReflect);
            walkMethod = swClass.getMethod("walk", Function.class);
            getClassNameMethod = sfClass.getMethod("getClassName");
            getMethodNameMethod = sfClass.getMethod("getMethodName");
        } catch (Throwable ignored) {
            // JDK 8: fall back to Thread.currentThread().getStackTrace().
            walker = null;
            walkMethod = null;
            getClassNameMethod = null;
            getMethodNameMethod = null;
        }
        STACK_WALKER = walker;
        STACK_WALKER_WALK = walkMethod;
        STACK_FRAME_GET_CLASS_NAME = getClassNameMethod;
        STACK_FRAME_GET_METHOD_NAME = getMethodNameMethod;
    }

    private SinkAllowlist() {
    }

    static boolean usesStackWalker() {
        return STACK_WALKER != null && STACK_WALKER_WALK != null && STACK_FRAME_GET_CLASS_NAME != null;
    }

    static boolean isAllowlistedThreadStart(Thread thread, String[] callerOut) {
        return isAllowlistedThreadStart(thread, null, callerOut);
    }

    static boolean isAllowlistedThreadStart(Thread thread, String explicitCaller, String[] callerOut) {
        if (thread == null) {
            return true;
        }
        if (RequestGate.isTrackedDispatchActive()) {
            return true;
        }
        Class<?> cls = thread.getClass();
        String clsName = cls.getName();
        if (isBootstrapOrPlatform(cls) && JVM_INTERNAL_THREAD_CLASSES.contains(clsName)) {
            return true;
        }
        if (SERVER_WORKER_THREAD_CLASSES.contains(clsName)) {
            return true;
        }
        if (thread instanceof ForkJoinWorkerThread) {
            // A ForkJoinWorkerThread is only allowed if its pool was triggered
            // by an active RequestGate tracked dispatch (handled above) or
            // commonPool compensation while already inside a tracked window/job;
            // any other FJP worker start (e.g. unhooked ForkJoinPool subclass or
            // ForkJoinTask.adapt outside window) fails closed.
            if (RequestGate.isInsideTrackedWindowOrJob()
                    && ((ForkJoinWorkerThread) thread).getPool() == java.util.concurrent.ForkJoinPool.commonPool()) {
                return true;
            }
            String caller = explicitCaller != null ? explicitCaller : firstExternalCaller();
            if (callerOut != null && callerOut.length > 0) {
                callerOut[0] = caller;
            }
            if ("org.postgresql.util.LazyCleanerImpl".equals(caller)
                    && ((ForkJoinWorkerThread) thread).getPool() == java.util.concurrent.ForkJoinPool.commonPool()) {
                return true;
            }
            return isAllowlistedJvmCaller(caller);
        }
        String caller = explicitCaller != null ? explicitCaller : firstExternalCaller();
        if (callerOut != null && callerOut.length > 0) {
            callerOut[0] = caller;
        }
        return isAllowlistedThreadStartCaller(caller);
    }

    static boolean isAllowlistedThreadStartCaller(String caller) {
        if (caller == null) {
            return false;
        }
        if (isAllowlistedJvmCaller(caller)) {
            return true;
        }
        if (SERVER_THREAD_START_CALLERS.contains(caller)) {
            return true;
        }
        if ("ch.qos.logback.core.AsyncAppenderBase".equals(caller)) {
            return ServerEntries.noteLogbackAsyncAppenderAndCheckSafe();
        }
        if (INFRA_THREAD_CALLERS.contains(caller)) {
            return true;
        }
        return false;
    }

    static boolean isAllowlistedVirtualThreadStart(Thread thread, String[] callerOut) {
        return isAllowlistedVirtualThreadStart(thread, null, callerOut);
    }

    static boolean isAllowlistedVirtualThreadStart(Thread thread, String explicitCaller, String[] callerOut) {
        if (thread == null) {
            return true;
        }
        if (RequestGate.isTrackedDispatchActive()) {
            return true;
        }
        String caller = explicitCaller != null ? explicitCaller : firstExternalCaller(true);
        if (callerOut != null && callerOut.length > 0) {
            callerOut[0] = caller;
        }
        // Tomcat virtual-thread request executor enters hooked CoyoteAdapter
        // (and AsyncContext.start enters RequestGate.handAsyncContext).
        if ("org.apache.tomcat.util.threads.VirtualThreadExecutor".equals(caller)
                || "org.apache.catalina.core.StandardVirtualThreadExecutor".equals(caller)) {
            return true;
        }
        return false;
    }

    static boolean isAllowlistedTpeExecute(Object executor, Object command, String[] callerOut) {
        return isAllowlistedTpeExecute(executor, command, null, callerOut);
    }

    static boolean isAllowlistedTpeExecute(Object executor, Object command, String explicitCaller, String[] callerOut) {
        if (RequestGate.isTrackedDispatchActive() || RequestGate.isTrackedTask(command)) {
            return true;
        }
        if (RequestGate.isAgentInternalPool(executor)) {
            return true;
        }
        if (executor != null && SERVER_POOL_CLASSES.contains(executor.getClass().getName())) {
            return true;
        }
        if (command != null && (SERVER_TASK_CLASSES.contains(command.getClass().getName())
                || INFRA_TASK_CLASSES.contains(command.getClass().getName()))) {
            return true;
        }
        String caller = explicitCaller != null ? explicitCaller : firstExternalCaller();
        if (callerOut != null && callerOut.length > 0) {
            callerOut[0] = caller;
        }
        return isAllowlistedPoolCaller(caller);
    }

    static boolean isAllowlistedStpeDelayedExecute(Object executor, Object task, String[] callerOut) {
        return isAllowlistedStpeDelayedExecute(executor, task, null, callerOut);
    }

    static boolean isAllowlistedStpeDelayedExecute(Object executor, Object task, String explicitCaller,
            String[] callerOut) {
        if (RequestGate.isTrackedDispatchActive() || RequestGate.isTrackedTask(task)) {
            return true;
        }
        if (RequestGate.isAgentInternalPool(executor)) {
            return true;
        }
        if (executor != null && SERVER_POOL_CLASSES.contains(executor.getClass().getName())) {
            return true;
        }
        if (task != null && (SERVER_TASK_CLASSES.contains(task.getClass().getName())
                || INFRA_TASK_CLASSES.contains(task.getClass().getName()))) {
            return true;
        }
        String caller = explicitCaller != null ? explicitCaller : firstExternalCaller();
        if (callerOut != null && callerOut.length > 0) {
            callerOut[0] = caller;
        }
        return isAllowlistedPoolCaller(caller);
    }

    static boolean isAllowlistedPoolCaller(String caller) {
        return caller != null && (SERVER_POOL_CALLERS.contains(caller)
                || INFRA_POOL_CALLERS.contains(caller)
                || isAllowlistedJvmCaller(caller));
    }

    static boolean isAllowlistedFjpSubmit(Object pool, Object task, String[] callerOut) {
        return isAllowlistedFjpSubmit(pool, task, null, callerOut);
    }

    static boolean isAllowlistedFjpSubmit(Object pool, Object task, String explicitCaller, String[] callerOut) {
        if (RequestGate.isTrackedDispatchActive() || RequestGate.isTrackedTask(task)) {
            return true;
        }
        // JDK 21 VirtualThread continuations run on VirtualThread.DEFAULT_SCHEDULER;
        // VirtualThread.start() was already audited (and latched/contaminated if
        // non-allowlisted) before submitting the continuation.
        if (task != null && "java.lang.VirtualThread$VThreadContinuation".equals(task.getClass().getName())) {
            return true;
        }
        String caller = explicitCaller != null ? explicitCaller : firstExternalCaller();
        if (callerOut != null && callerOut.length > 0) {
            callerOut[0] = caller;
        }
        if ("java.lang.VirtualThread".equals(caller)) {
            return true;
        }
        // PostgreSQL JDBC 42.7.10+ (LazyCleanerImpl.java:175-235, JDK 8 root):
        // submits only its own driver-internal ReferenceQueue polling lambda to
        // ForkJoinPool.commonPool(); non-commonPool FJP submits stay fail-closed.
        if ("org.postgresql.util.LazyCleanerImpl".equals(caller)
                && pool == java.util.concurrent.ForkJoinPool.commonPool()) {
            return true;
        }
        return false;
    }

    static boolean isAllowlistedTimerSched(Object timer, Object task, String[] callerOut) {
        return isAllowlistedTimerSched(timer, task, null, callerOut);
    }

    static boolean isAllowlistedTimerSched(Object timer, Object task, String explicitCaller, String[] callerOut) {
        if (RequestGate.isTrackedDispatchActive()) {
            return true;
        }
        String caller = explicitCaller != null ? explicitCaller : firstExternalCaller();
        if (callerOut != null && callerOut.length > 0) {
            callerOut[0] = caller;
        }
        if (caller != null && (isAllowlistedJvmCaller(caller)
                || "org.eclipse.jetty.util.thread.TimerScheduler".equals(caller)
                || INFRA_POOL_CALLERS.contains(caller))) {
            return true;
        }
        // PostgreSQL JDBC 42.7.4 (PgConnection.java:1349-1352, StatementCancelTimerTask.java):
        // PgStatement query-timeout cancellation schedules only driver-internal
        // StatementCancelTimerTask; arbitrary TimerTasks passed to addTimerTask fail closed.
        if ("org.postgresql.jdbc.PgConnection".equals(caller)
                && task != null
                && "org.postgresql.jdbc.StatementCancelTimerTask".equals(task.getClass().getName())) {
            return true;
        }
        return false;
    }

    static void audit(String sink, boolean allowed, String detail, Object recv, Object task, String caller) {
        if (!AUDIT) {
            return;
        }
        System.err.println("KEPLOY_SINK_AUDIT sink=" + sink
                + " allowed=" + allowed
                + " detail=" + detail
                + " recv=" + (recv == null ? "null" : recv.getClass().getName())
                + " task=" + (task == null ? "null" : task.getClass().getName())
                + " caller=" + (caller == null ? "null" : caller));
    }

    private static boolean isAllowlistedJvmCaller(String caller) {
        return caller != null && JVM_INTERNAL_CALLER_CLASSES.contains(caller);
    }

    private static boolean isBootstrapOrPlatform(Class<?> cls) {
        ClassLoader cl = cls.getClassLoader();
        if (cl == null) {
            return true;
        }
        // JDK 9+ platform classloader (e.g. java.logging).
        ClassLoader sys = ClassLoader.getSystemClassLoader();
        return sys != null && cl == sys.getParent();
    }

    static String firstExternalCaller() {
        return firstExternalCaller(false, null);
    }

    static String firstExternalCaller(final boolean skipVirtualThreadFrames) {
        return firstExternalCaller(skipVirtualThreadFrames, null);
    }

    // Exact, closed, cited allowlists of internal server caller frames ("class#method")
    // per hooked server-owned executor/scheduler sink (ServerEntries.SERVER_EXECUTOR_SINKS).
    // No package-prefix wildcards are used: any unlisted class or method—including public
    // server forwarding APIs and public helper classes such as Jetty Server$ServerContext.execute,
    // ContextHandler$ScopedContext.execute, VirtualThreads.execute, Scheduler.schedule(Runnable,
    // Duration), SerializedInvoker, Sweeper, LowResourceMonitor, ByteArrayEndPoint,
    // Undertow WorkerUtils.executeAfter, HttpServerExchange.dispatch, ParseTimeoutUpdater,
    // ConnectionUtils, or XNIO Channels.resumeReadsAsync / EmptyStreamSourceChannel—fails
    // closed automatically.
    //
    // Thin public Jetty/Undertow delegates (EatWhatYouKill, AdaptiveExecutionStrategy,
    // SelectorManager#execute, HttpChannel#execute, ServletChannel#execute,
    // ContextHandler$ScopedContext#execute, Server$ServerContext#execute,
    // VirtualThreads#execute, WorkerUtils, ParseTimeoutUpdater, ConnectionUtils) are
    // transparently skipped during stack walking so the real caller above them is validated
    // (and Jetty pool callers also validate the exact internal task class and owner chain).
    private static final Set<String> JETTY_POOL_BASE_CALLERS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            // Jetty 9.4.57 / 11.0.24 / 12.0.16 / 12.1.15 jetty-server AbstractConnector.java:
            // launches internal Acceptor loop on connector startup (also validates task is
            // AbstractConnector$Acceptor whose enclosing connector is exact ServerConnector).
            "org.eclipse.jetty.server.AbstractConnector#doStart",
            // Jetty 9.4.57 / 11.0.24 / 12.0.16 / 12.1.15 jetty-io ManagedSelector.java:
            // internal NIO selector startup and private execute() (reached through
            // transparently skipped SelectorManager#execute or execution strategies;
            // requires exact ManagedSelector task owned by ServerConnectorManager).
            "org.eclipse.jetty.io.ManagedSelector#doStart",
            "org.eclipse.jetty.io.ManagedSelector#execute",
            "org.eclipse.jetty.io.ManagedSelector$Accept#run",
            "org.eclipse.jetty.io.ManagedSelector$CreateEndPoint#run",
            "org.eclipse.jetty.io.ManagedSelector$DestroyEndPoint#run",
            "org.eclipse.jetty.io.ManagedSelector$SelectorProducer#produce",
            // Jetty 9.4.57 / 11.0.24 / 12.0.16 / 12.1.15: QTP / ReservedThread worker roots
            // running already-admitted EatWhatYouKill / AdaptiveExecutionStrategy loops
            // (requires exact internal Jetty task + ServerConnector owner chain).
            "org.eclipse.jetty.util.thread.QueuedThreadPool$Runner#run",
            "org.eclipse.jetty.util.thread.QueuedThreadPool$Runner#doRunJob",
            "org.eclipse.jetty.util.thread.ReservedThreadExecutor$ReservedThread#run",
            // Jetty 9.4.57 / 11.0.24 jetty-server HttpConnection / HttpChannelState / HttpInput:
            // internal HTTP/1.1 connection open/complete, async dispatch (HttpChannelState.java:
            // scheduleDispatch calls _channel.execute(_channel)), and input wake
            // (all require exact internal Jetty task classes).
            "org.eclipse.jetty.server.HttpConnection#onOpen",
            "org.eclipse.jetty.server.HttpConnection#onCompleted",
            "org.eclipse.jetty.server.HttpChannelState#scheduleDispatch",
            "org.eclipse.jetty.server.HttpInput#wake",
            // Jetty 12.0.16 / 12.1.15 jetty-server internal HttpConnection & ee10/ee11
            // ServletChannelState#scheduleDispatch (reaches QTP via transparently skipped
            // ServletChannel#execute -> ScopedContext#execute -> ServerContext/VirtualThreads#execute;
            // validates exact ScopedContext$$Lambda wrapping ServletChannel$$Lambda -> ServletChannel).
            "org.eclipse.jetty.server.internal.HttpConnection#onOpen",
            "org.eclipse.jetty.server.internal.HttpConnection$HttpStreamOverHTTP1#resume",
            "org.eclipse.jetty.ee10.servlet.ServletChannelState#scheduleDispatch",
            "org.eclipse.jetty.ee11.servlet.ServletChannelState#scheduleDispatch",
            // Jetty 9.4.57 / 11.0.24 / 12.0.16 / 12.1.15 jetty-util ReservedThreadExecutor.java:
            // private startReservedThread() spawns only its own ReservedThread worker.
            "org.eclipse.jetty.util.thread.ReservedThreadExecutor#startReservedThread",
            // Jetty 9.4 / 11 / 12.0 / 12.1 annotations AnnotationConfiguration.java:
            // startup bytecode annotation scan joined before server serves requests.
            "org.eclipse.jetty.annotations.AnnotationConfiguration#scanForAnnotations",
            "org.eclipse.jetty.ee10.annotations.AnnotationConfiguration#scanForAnnotations",
            "org.eclipse.jetty.ee11.annotations.AnnotationConfiguration#scanForAnnotations"
    )));

    // Exact Jetty internal Runnable classes permitted when QTP/ReservedThreadExecutor
    // worker loops (or transparently skipped execution strategies / HttpChannel#execute)
    // dispatch a task onto Jetty's pool. Never matches an app/library Runnable or lambda.
    private static final Set<String> JETTY_INTERNAL_POOL_TASK_CLASSES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "org.eclipse.jetty.util.thread.strategy.EatWhatYouKill",
            "org.eclipse.jetty.util.thread.strategy.AdaptiveExecutionStrategy",
            "org.eclipse.jetty.io.ChannelEndPoint$1",
            "org.eclipse.jetty.io.ChannelEndPoint$2",
            "org.eclipse.jetty.io.SelectableChannelEndPoint$1",
            "org.eclipse.jetty.io.SelectableChannelEndPoint$2",
            "org.eclipse.jetty.io.SocketChannelEndPoint",
            "org.eclipse.jetty.io.ManagedSelector$Accept",
            "org.eclipse.jetty.io.ManagedSelector$CreateEndPoint",
            "org.eclipse.jetty.io.ManagedSelector$DestroyEndPoint",
            "org.eclipse.jetty.io.ManagedSelector$Connect",
            "org.eclipse.jetty.io.ManagedSelector$CloseConnections",
            "org.eclipse.jetty.server.HttpConnection",
            "org.eclipse.jetty.server.HttpChannel",
            "org.eclipse.jetty.server.HttpChannelOverHttp",
            "org.eclipse.jetty.server.AsyncContextState$1",
            "org.eclipse.jetty.server.internal.HttpConnection",
            "org.eclipse.jetty.io.ssl.SslConnection$DecryptedEndPoint",
            "org.eclipse.jetty.io.ssl.SslConnection$SslEndPoint"
    )));

    // Exact ServerConnector classes permitted to start an Acceptor via AbstractConnector#doStart.
    private static final Set<String> ALLOWED_JETTY_CONNECTOR_CLASSES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "org.eclipse.jetty.server.ServerConnector",
            "org.eclipse.jetty.server.NetworkTrafficServerConnector"
    )));

    // QueuedThreadPool and ExecutorThreadPool also accept internal delegation from the
    // already-hooked Jetty pool wrappers (each wrapper validates its own caller on entry).
    private static final Set<String> JETTY_BACKING_POOL_CALLERS = unionSets(JETTY_POOL_BASE_CALLERS, Arrays.asList(
            "org.eclipse.jetty.util.thread.MonitoredQueuedThreadPool#execute",
            "org.eclipse.jetty.util.thread.ReservedThreadExecutor#execute",
            "org.eclipse.jetty.util.thread.TryExecutor$NoTryExecutor#execute"
    ));

    // ReservedThreadExecutor also accepts tryExecute delegation from the already-hooked
    // QueuedThreadPool and ExecutorThreadPool (which validate their own callers on entry).
    private static final Set<String> JETTY_RESERVED_EXEC_CALLERS = unionSets(JETTY_POOL_BASE_CALLERS, Arrays.asList(
            "org.eclipse.jetty.util.thread.QueuedThreadPool#tryExecute",
            "org.eclipse.jetty.util.thread.ExecutorThreadPool#tryExecute"
    ));

    // Exact cited internal callers of Jetty ScheduledExecutorScheduler / TimerScheduler.
    // Note: Scheduler#schedule(Runnable, Duration), Sweeper#activate, and LowResourceMonitor
    // are intentionally ABSENT so calls through those public APIs fail closed automatically.
    private static final Set<String> JETTY_SCHEDULER_CALLERS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            // Guarded on entry by hooked IdleTimeout#scheduleIdleTimeout (exact EndPoint subclasses only).
            "org.eclipse.jetty.io.IdleTimeout#scheduleIdleTimeout",
            // Guarded on entry by hooked CyclicTimeout#schedule (exact internal subclasses & callers only).
            "org.eclipse.jetty.io.CyclicTimeout$Wakeup#schedule",
            // Jetty 9.4.57 / 11.0.24 / 12.0.16 / 12.1.15: servlet async request timeout.
            "org.eclipse.jetty.server.HttpChannelState#nextAction",
            "org.eclipse.jetty.ee10.servlet.ServletChannelState#nextAction",
            "org.eclipse.jetty.ee11.servlet.ServletChannelState#nextAction",
            // Jetty 9.4.57 / 11.0.24 / 12.0.16 / 12.1.15: HTTP session scavenger timer.
            "org.eclipse.jetty.server.session.HouseKeeper#startScavenging",
            "org.eclipse.jetty.server.session.HouseKeeper$Runner#run",
            "org.eclipse.jetty.session.HouseKeeper#startScavenging",
            "org.eclipse.jetty.session.HouseKeeper$Runner#run",
            // Jetty 9.4.57 / 11.0.24 / 12.0.16 / 12.1.15: internal TimerScheduler loop re-arm.
            "org.eclipse.jetty.util.thread.TimerScheduler#run"
    )));

    // Exact cited Jetty internal subclasses & callers of public abstract CyclicTimeout.
    private static final Set<String> ALLOWED_JETTY_CYCLIC_TIMEOUT_CLASSES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    // Jetty 9.4.57 / 11.0.24 / 12.0.16 / 12.1.15 jetty-io CyclicTimeouts.java.
                    "org.eclipse.jetty.io.CyclicTimeouts$Timeouts",
                    // Jetty 9.4.57 / 11.0.24 jetty-server Session.java.
                    "org.eclipse.jetty.server.session.Session$SessionInactivityTimer$1",
                    // Jetty 12.0.16 / 12.1.15 jetty-session SessionInactivityTimer.java.
                    "org.eclipse.jetty.session.SessionInactivityTimer$1"
            )));

    private static final Set<String> JETTY_CYCLIC_TIMEOUT_CALLERS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    // Guarded on entry by hooked CyclicTimeouts#schedule(Expirable).
                    "org.eclipse.jetty.io.CyclicTimeouts#schedule",
                    "org.eclipse.jetty.server.session.Session$SessionInactivityTimer#schedule",
                    "org.eclipse.jetty.session.SessionInactivityTimer#schedule"
            )));

    // Exact cited Jetty internal server subclasses & callers of public abstract CyclicTimeouts.
    private static final Set<String> ALLOWED_JETTY_CYCLIC_TIMEOUTS_CLASSES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    // Jetty 12.0.16 / 12.1.15 jetty-server QoSHandler.java & DoSHandler.java.
                    "org.eclipse.jetty.server.handler.QoSHandler$Timeouts",
                    "org.eclipse.jetty.server.handler.DoSHandler$1"
            )));

    private static final Set<String> JETTY_CYCLIC_TIMEOUTS_CALLERS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "org.eclipse.jetty.server.handler.QoSHandler#suspend",
                    "org.eclipse.jetty.server.handler.DoSHandler#newTracker"
            )));

    // Exact cited Jetty internal network EndPoint subclasses of public abstract IdleTimeout.
    // ByteArrayEndPoint and LocalConnector$LocalEndPoint are intentionally ABSENT because
    // app code can instantiate them directly with arbitrary Callbacks to launder onto Scheduler.
    // The classes below can be instantiated by app code too, so each also has to be owned by a
    // ServerConnector's ManagedSelector (isServerConnectorOwnedEndPoint).
    private static final Set<String> ALLOWED_JETTY_IDLE_TIMEOUT_CLASSES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "org.eclipse.jetty.io.SocketChannelEndPoint",
                    "org.eclipse.jetty.io.ChannelEndPoint",
                    "org.eclipse.jetty.io.ssl.SslConnection$DecryptedEndPoint",
                    "org.eclipse.jetty.io.ssl.SslConnection$SslEndPoint"
            )));

    // Exact cited internal callers of Undertow/XNIO org.xnio.nio.WorkerThread.
    // Note: public forwarders and public callback-bearing helpers (WorkerUtils,
    // HttpServerExchange#dispatch, PipeliningExecutor, ChannelListeners, Channels#resume*Async,
    // ParseTimeoutUpdater, ConnectionUtils, EmptyStreamSourceChannel, FixedLengthStreamSourceChannel,
    // NullStreamSinkChannel, EmptyStreamSourceConduit, NullStreamSinkConduit, IdleTimeoutConduit,
    // ReadTimeoutStreamSourceConduit, WriteTimeoutStreamSinkConduit, RateLimitingStreamSinkConduit,
    // DeflatingStreamSinkConduit, ReadDispatchChannel/WriteDispatchChannel#invokeListener, SslConduit)
    // are intentionally ABSENT; WorkerUtils, ParseTimeoutUpdater, and ConnectionUtils are
    // transparently skipped so only internal Undertow HTTP protocol callers above them pass.
    private static final Set<String> XNIO_WORKER_THREAD_CALLERS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            // XNIO 3.8.16 xnio-nio: package-private TCP accept loop, token/back-off management,
            // repeat-key ticks, and WorkerThread#run loop (for already-admitted ParseTimeoutUpdater#run).
            "org.xnio.nio.NioTcpServer$1#getConnectionCount",
            "org.xnio.nio.NioTcpServerHandle#channelClosed",
            "org.xnio.nio.NioTcpServerHandle#executeSetTask",
            "org.xnio.nio.NioTcpServerHandle#initializeTokenCount",
            "org.xnio.nio.NioTcpServerHandle#resume",
            "org.xnio.nio.NioTcpServerHandle#setThreadNewCount",
            "org.xnio.nio.NioTcpServerHandle#suspend",
            "org.xnio.nio.NioTcpServerHandle#startBackOff",
            "org.xnio.nio.QueuedNioTcpServer2#acceptTask",
            "org.xnio.nio.QueuedNioTcpServer2#handleReady",
            "org.xnio.nio.WorkerThread$RepeatKey#run",
            "org.xnio.nio.WorkerThread#run",
            // Undertow 2.2.37 / 2.3.18 undertow-core: HTTP/1.1 protocol accept/read/close lifecycle
            // (reached directly or through transparently skipped WorkerUtils / ParseTimeoutUpdater /
            // ConnectionUtils), internal Date header cache timer, session expiry, and servlet async timeout.
            "io.undertow.server.protocol.http.HttpOpenListener#closeConnections",
            "io.undertow.server.protocol.http.HttpReadListener#handleEventWithNoRunningRequest",
            "io.undertow.server.protocol.http.HttpReadListener#exchangeComplete",
            "io.undertow.server.protocol.http.HttpReadListener#newRequest",
            "io.undertow.Undertow$ListenerInfo#suspend",
            "io.undertow.util.DateUtils#getCurrentDateTime",
            "io.undertow.server.session.InMemorySessionManager$SessionImpl#bumpTimeout",
            "io.undertow.server.session.InMemorySessionManager$SessionImpl$2$1#run",
            "io.undertow.servlet.spec.AsyncContextImpl#updateTimeout"
    )));

    private static final Map<String, Set<String>> SERVER_EXECUTOR_SINK_CALLERS = buildServerExecutorSinkCallers();

    private static Map<String, Set<String>> buildServerExecutorSinkCallers() {
        Map<String, Set<String>> m = new HashMap<>();
        m.put("org.eclipse.jetty.util.thread.QueuedThreadPool", JETTY_BACKING_POOL_CALLERS);
        m.put("org.eclipse.jetty.util.thread.ExecutorThreadPool", JETTY_BACKING_POOL_CALLERS);
        m.put("org.eclipse.jetty.util.thread.MonitoredQueuedThreadPool", JETTY_POOL_BASE_CALLERS);
        m.put("org.eclipse.jetty.util.thread.TryExecutor$NoTryExecutor", JETTY_POOL_BASE_CALLERS);
        m.put("org.eclipse.jetty.util.thread.ReservedThreadExecutor", JETTY_RESERVED_EXEC_CALLERS);
        m.put("org.eclipse.jetty.util.thread.ScheduledExecutorScheduler", JETTY_SCHEDULER_CALLERS);
        m.put("org.eclipse.jetty.util.thread.TimerScheduler", JETTY_SCHEDULER_CALLERS);
        m.put("org.eclipse.jetty.io.CyclicTimeout", JETTY_CYCLIC_TIMEOUT_CALLERS);
        m.put("org.eclipse.jetty.io.CyclicTimeouts", JETTY_CYCLIC_TIMEOUTS_CALLERS);
        // PipeliningExecutor is a public Undertow utility wrapper not invoked by Undertow's
        // core HTTP request path; empty allowlist ensures any call fails closed.
        m.put("io.undertow.util.PipeliningExecutor", Collections.<String>emptySet());
        m.put("org.xnio.nio.WorkerThread", XNIO_WORKER_THREAD_CALLERS);
        return Collections.unmodifiableMap(m);
    }

    private static Set<String> unionSets(Set<String> base, java.util.Collection<String> extra) {
        Set<String> out = new HashSet<>(base);
        out.addAll(extra);
        return Collections.unmodifiableSet(out);
    }

    static String firstExternalCallerFrameSkipping(final String skipClassName) {
        if (STACK_WALKER != null && STACK_WALKER_WALK != null
                && STACK_FRAME_GET_CLASS_NAME != null && STACK_FRAME_GET_METHOD_NAME != null) {
            try {
                Function<Stream<?>, String> finder = new Function<Stream<?>, String>() {
                    @Override
                    public String apply(Stream<?> stream) {
                        final boolean[] seenSelf = {false};
                        Optional<String> found = stream
                                .map(SinkAllowlist::frameClassAndMethod)
                                .filter(cm -> {
                                    if (cm == null) {
                                        return false;
                                    }
                                    int hash = cm.indexOf('#');
                                    String cn = hash >= 0 ? cm.substring(0, hash) : cm;
                                    String mn = hash >= 0 ? cm.substring(hash + 1) : "";
                                    if (!seenSelf[0]) {
                                        if ("io.keploy.dedup.SinkAllowlist".equals(cn)) {
                                            seenSelf[0] = true;
                                        }
                                        return false;
                                    }
                                    return !isSkippedServerSinkFrame(cn, mn, skipClassName);
                                })
                                .findFirst();
                        return found.orElse(null);
                    }
                };
                return (String) STACK_WALKER_WALK.invoke(STACK_WALKER, finder);
            } catch (Throwable ignored) {
                // Fall back to getStackTrace below.
            }
        }
        StackTraceElement[] frames = Thread.currentThread().getStackTrace();
        for (int i = 1; i < frames.length; i++) {
            String cn = frames[i].getClassName();
            String mn = frames[i].getMethodName();
            if (!isSkippedServerSinkFrame(cn, mn, skipClassName)) {
                return cn + "#" + mn;
            }
        }
        return null;
    }

    private static final String UNDERTOW_SESSION_IMPL_CLASS =
            "io.undertow.server.session.InMemorySessionManager$SessionImpl";
    private static final String UNDERTOW_SESSION_CANCEL_TASK_CLASS =
            "io.undertow.server.session.InMemorySessionManager$SessionImpl$2";
    private static final String UNDERTOW_SESSION_CANCEL_TASK_CALLER =
            UNDERTOW_SESSION_CANCEL_TASK_CLASS + "#run";
    private static final String UNDERTOW_SESSION_EXPIRY_WORKER_TASK_CLASS =
            "io.undertow.server.session.InMemorySessionManager$SessionImpl$2$1";

    /**
     * Returns {@code true} iff an outside-window {@code org.xnio.XnioWorker.execute(Runnable)}
     * call is Undertow's own {@code InMemorySessionManager$SessionImpl} timer-driven session
     * expiry dispatch (Undertow 2.2.37 / 2.3.18 {@code SessionImpl$2#run} dispatching
     * {@code new SessionImpl$2$1(this)} onto {@code SessionImpl.this.worker}).
     *
     * <p>Every part of the dispatch is verified by construction so no app or library
     * {@code XnioWorker.execute} call can pass:
     * <ol>
     *   <li>{@code receiver != null} and {@code task != null};</li>
     *   <li>the immediate external caller frame (skipping only Keploy frames and
     *       {@code org.xnio.XnioWorker} itself, never reflection or app frames) is
     *       exact {@code io.undertow.server.session.InMemorySessionManager$SessionImpl$2#run};</li>
     *   <li>{@code task}'s exact runtime class is
     *       {@code io.undertow.server.session.InMemorySessionManager$SessionImpl$2$1};</li>
     *   <li>owner-identity chain: {@code task.this$1} is an exact
     *       {@code InMemorySessionManager$SessionImpl$2} in the same {@link ClassLoader},
     *       its {@code this$0} is an exact {@code InMemorySessionManager$SessionImpl} in
     *       the same {@link ClassLoader}, {@code session.cancelTask == cancelTask}, and
     *       {@code session.worker == receiver}.</li>
     * </ol>
     */
    static boolean isAllowedUndertowSessionExpiryXnioDispatch(Object receiver, Runnable task) {
        if (receiver == null || task == null
                || !UNDERTOW_SESSION_EXPIRY_WORKER_TASK_CLASS.equals(task.getClass().getName())) {
            return false;
        }
        String callerFrame = firstExternalCallerFrameSkipping("org.xnio.XnioWorker");
        boolean allowed = isAllowedUndertowSessionExpiryXnioDispatch(receiver, task, callerFrame);
        audit("xnio-worker:execute", allowed, "caller", receiver, task, callerFrame);
        return allowed;
    }

    static boolean isAllowedUndertowSessionExpiryXnioDispatch(Object receiver, Runnable task, String callerFrame) {
        if (receiver == null || task == null || !UNDERTOW_SESSION_CANCEL_TASK_CALLER.equals(callerFrame)) {
            return false;
        }
        Class<?> taskClass = task.getClass();
        if (!UNDERTOW_SESSION_EXPIRY_WORKER_TASK_CLASS.equals(taskClass.getName())) {
            return false;
        }
        ClassLoader taskLoader = taskClass.getClassLoader();
        try {
            Object cancelTask = readField(task, "this$1");
            if (cancelTask == null
                    || !UNDERTOW_SESSION_CANCEL_TASK_CLASS.equals(cancelTask.getClass().getName())
                    || cancelTask.getClass().getClassLoader() != taskLoader) {
                return false;
            }
            Object sessionImpl = readField(cancelTask, "this$0");
            if (sessionImpl == null
                    || !UNDERTOW_SESSION_IMPL_CLASS.equals(sessionImpl.getClass().getName())
                    || sessionImpl.getClass().getClassLoader() != taskLoader) {
                return false;
            }
            Object sessionCancelTask = readField(sessionImpl, "cancelTask");
            Object sessionWorker = readField(sessionImpl, "worker");
            return sessionCancelTask == cancelTask && sessionWorker == receiver;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean isAllowedServerExecutorCaller(String sinkName, String callerFrame, Object receiver) {
        return isAllowedServerExecutorCaller(sinkName, callerFrame, receiver, null);
    }

    static boolean isAllowedServerExecutorCaller(String sinkName, String callerFrame, Object receiver, Object task) {
        if (sinkName == null) {
            return false;
        }
        if ("org.eclipse.jetty.io.IdleTimeout".equals(sinkName)) {
            return receiver != null && ALLOWED_JETTY_IDLE_TIMEOUT_CLASSES.contains(receiver.getClass().getName())
                    && isServerConnectorOwnedEndPoint(receiver);
        }
        if ("org.eclipse.jetty.io.CyclicTimeout".equals(sinkName)) {
            if (receiver == null || !ALLOWED_JETTY_CYCLIC_TIMEOUT_CLASSES.contains(receiver.getClass().getName())) {
                return false;
            }
            return callerFrame != null && JETTY_CYCLIC_TIMEOUT_CALLERS.contains(callerFrame);
        }
        if ("org.eclipse.jetty.io.CyclicTimeouts".equals(sinkName)) {
            if (receiver == null || !ALLOWED_JETTY_CYCLIC_TIMEOUTS_CLASSES.contains(receiver.getClass().getName())) {
                return false;
            }
            return callerFrame != null && JETTY_CYCLIC_TIMEOUTS_CALLERS.contains(callerFrame);
        }
        if (callerFrame == null) {
            return false;
        }
        Set<String> allowed = SERVER_EXECUTOR_SINK_CALLERS.get(sinkName);
        if (allowed == null || !allowed.contains(callerFrame)) {
            return false;
        }
        // Extra task/owner guards so neither subclassed AbstractConnector / ManagedSelector /
        // SelectorManager / HttpConnection nor worker-loop strategy dispatches can carry an
        // arbitrary user Runnable.
        if ("org.xnio.nio.WorkerThread#run".equals(callerFrame)) {
            // WorkerThread#run is only permitted for already-admitted ParseTimeoutUpdater#run re-arms.
            return task != null && "io.undertow.server.protocol.ParseTimeoutUpdater".equals(task.getClass().getName());
        }
        if ("org.eclipse.jetty.util.thread.TimerScheduler#run".equals(callerFrame)) {
            // TimerScheduler#run only re-arms itself (this.schedule(this, 1, SECONDS)).
            return task != null && task == receiver
                    && "org.eclipse.jetty.util.thread.TimerScheduler".equals(task.getClass().getName());
        }
        if ("org.eclipse.jetty.server.AbstractConnector#doStart".equals(callerFrame)) {
            return isAllowedJettyAcceptorTask(task);
        }
        if ("org.eclipse.jetty.server.HttpChannelState#scheduleDispatch".equals(callerFrame)) {
            if (task == null) {
                return false;
            }
            String tc = task.getClass().getName();
            return "org.eclipse.jetty.server.HttpChannelOverHttp".equals(tc)
                    || "org.eclipse.jetty.server.HttpChannel".equals(tc);
        }
        if ("org.eclipse.jetty.ee10.servlet.ServletChannelState#scheduleDispatch".equals(callerFrame)) {
            return isAllowedJettyScopedServletDispatchTask(task, "org.eclipse.jetty.ee10.servlet.ServletChannel");
        }
        if ("org.eclipse.jetty.ee11.servlet.ServletChannelState#scheduleDispatch".equals(callerFrame)) {
            return isAllowedJettyScopedServletDispatchTask(task, "org.eclipse.jetty.ee11.servlet.ServletChannel");
        }
        if (isJettyPoolSink(sinkName)
                && !"org.eclipse.jetty.util.thread.ReservedThreadExecutor#startReservedThread".equals(callerFrame)
                && !"org.eclipse.jetty.annotations.AnnotationConfiguration#scanForAnnotations".equals(callerFrame)
                && !"org.eclipse.jetty.ee10.annotations.AnnotationConfiguration#scanForAnnotations".equals(callerFrame)
                && !"org.eclipse.jetty.ee11.annotations.AnnotationConfiguration#scanForAnnotations".equals(callerFrame)
                && !"org.eclipse.jetty.util.thread.MonitoredQueuedThreadPool#execute".equals(callerFrame)
                && !"org.eclipse.jetty.util.thread.ReservedThreadExecutor#execute".equals(callerFrame)
                && !"org.eclipse.jetty.util.thread.TryExecutor$NoTryExecutor#execute".equals(callerFrame)
                && !"org.eclipse.jetty.util.thread.QueuedThreadPool#tryExecute".equals(callerFrame)
                && !"org.eclipse.jetty.util.thread.ExecutorThreadPool#tryExecute".equals(callerFrame)) {
            return isAllowedJettyInternalPoolTask(task);
        }
        return true;
    }

    // Jetty 12.0 / 12.1 ServletChannelState#scheduleDispatch calls
    // _servletChannel.execute(_servletChannel::handle, req) ->
    // ContextHandler$ScopedContext.execute(runnable, req) ->
    // Server$ServerContext.execute / VirtualThreads.execute(pool, scopedLambda).
    // Only a ScopedContext lambda wrapping a ServletChannel lambda capturing an exact
    // ServletChannel instance is allowed; any app Runnable fails closed.
    private static boolean isAllowedJettyScopedServletDispatchTask(Object task, String expectedServletChannelClass) {
        if (task == null) {
            return false;
        }
        String taskClass = task.getClass().getName();
        if (!taskClass.startsWith("org.eclipse.jetty.server.handler.ContextHandler$ScopedContext$$Lambda")) {
            return false;
        }
        String expectedStateLambdaPrefix = expectedServletChannelClass + "State$$Lambda";
        String expectedChannelLambdaPrefix = expectedServletChannelClass + "$$Lambda";
        try {
            for (java.lang.reflect.Field f : task.getClass().getDeclaredFields()) {
                f.setAccessible(true);
                Object inner = f.get(task);
                if (inner == null) {
                    continue;
                }
                String innerClass = inner.getClass().getName();
                if (innerClass.startsWith(expectedStateLambdaPrefix)
                        || innerClass.startsWith(expectedChannelLambdaPrefix)) {
                    for (java.lang.reflect.Field innerField : inner.getClass().getDeclaredFields()) {
                        innerField.setAccessible(true);
                        Object captured = innerField.get(inner);
                        if (captured != null && expectedServletChannelClass.equals(captured.getClass().getName())) {
                            return true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            return false;
        }
        return false;
    }

    private static boolean isAllowedJettyInternalPoolTask(Object task) {
        if (task == null) {
            return false;
        }
        String taskClass = task.getClass().getName();
        if ("org.eclipse.jetty.util.thread.strategy.EatWhatYouKill".equals(taskClass)
                || "org.eclipse.jetty.util.thread.strategy.AdaptiveExecutionStrategy".equals(taskClass)) {
            return isAllowedJettyExecutionStrategyTask(task);
        }
        if (taskClass.startsWith("org.eclipse.jetty.io.ManagedSelector$")) {
            return isAllowedJettyManagedSelectorTask(task, taskClass);
        }
        return JETTY_INTERNAL_POOL_TASK_CLASSES.contains(taskClass);
    }

    private static boolean isAllowedJettyExecutionStrategyTask(Object strategy) {
        try {
            Object producer = readField(strategy, "_producer");
            if (producer == null) {
                return false;
            }
            if (!"org.eclipse.jetty.io.ManagedSelector$SelectorProducer".equals(producer.getClass().getName())) {
                return false;
            }
            Object managedSelector = readField(producer, "this$0");
            return isExactServerConnectorManagedSelector(managedSelector);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isAllowedJettyManagedSelectorTask(Object task, String taskClass) {
        try {
            if (taskClass.startsWith("org.eclipse.jetty.io.ManagedSelector$$Lambda")) {
                for (java.lang.reflect.Field f : task.getClass().getDeclaredFields()) {
                    f.setAccessible(true);
                    Object v = f.get(task);
                    if (v == null) {
                        continue;
                    }
                    String vClass = v.getClass().getName();
                    if ("org.eclipse.jetty.io.ManagedSelector".equals(vClass)) {
                        return isExactServerConnectorManagedSelector(v);
                    }
                    if ("org.eclipse.jetty.util.thread.strategy.EatWhatYouKill".equals(vClass)
                            || "org.eclipse.jetty.util.thread.strategy.AdaptiveExecutionStrategy".equals(vClass)) {
                        return isAllowedJettyExecutionStrategyTask(v);
                    }
                    if ("org.eclipse.jetty.io.ManagedSelector$SelectorProducer".equals(vClass)) {
                        return isExactServerConnectorManagedSelector(readField(v, "this$0"));
                    }
                }
                return false;
            }
            if (!JETTY_INTERNAL_POOL_TASK_CLASSES.contains(taskClass)) {
                return false;
            }
            Object managedSelector = readField(task, "this$0");
            return isExactServerConnectorManagedSelector(managedSelector);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isExactServerConnectorManagedSelector(Object managedSelector) {
        if (managedSelector == null
                || !"org.eclipse.jetty.io.ManagedSelector".equals(managedSelector.getClass().getName())) {
            return false;
        }
        try {
            Object selectorManager = readField(managedSelector, "_selectorManager");
            if (selectorManager == null
                    || !"org.eclipse.jetty.server.ServerConnector$ServerConnectorManager"
                            .equals(selectorManager.getClass().getName())) {
                return false;
            }
            Object connector = readField(selectorManager, "this$0");
            return connector != null && ALLOWED_JETTY_CONNECTOR_CLASSES.contains(connector.getClass().getName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    // The exact network EndPoint classes in ALLOWED_JETTY_IDLE_TIMEOUT_CLASSES have public
    // constructors (SocketChannelEndPoint(SocketChannel, ManagedSelector, SelectionKey, Scheduler) and
    // SslConnection(...) in Jetty 9.4.57 / 11.0.24 / 12.0.16 / 12.1.15), so app or library code can build
    // one around its own channel with its own Connection and launder that Connection's onIdleExpired
    // onto the connector Scheduler, exactly as with ByteArrayEndPoint. Only an endpoint that a
    // ServerConnector's own ManagedSelector created passes: ServerConnector#newEndPoint arms its idle
    // timeout with _selector set to that ManagedSelector and _key set to the SelectionKey that registers
    // _channel with that ManagedSelector's NIO Selector (ManagedSelector#createEndPoint, all four
    // versions). An SSL endpoint passes only when its enclosing SslConnection wraps such an endpoint.
    private static boolean isServerConnectorOwnedEndPoint(Object endPoint) {
        try {
            String cls = endPoint.getClass().getName();
            if ("org.eclipse.jetty.io.ssl.SslConnection$DecryptedEndPoint".equals(cls)
                    || "org.eclipse.jetty.io.ssl.SslConnection$SslEndPoint".equals(cls)) {
                Object ssl = readField(endPoint, "this$0");
                if (ssl == null || !"org.eclipse.jetty.io.ssl.SslConnection".equals(ssl.getClass().getName())) {
                    return false;
                }
                Object network = readField(ssl, "_endPoint");
                return network != null && network != endPoint
                        && "org.eclipse.jetty.io.SocketChannelEndPoint".equals(network.getClass().getName())
                        && isServerConnectorOwnedEndPoint(network);
            }
            Object managedSelector = readField(endPoint, "_selector");
            if (!isExactServerConnectorManagedSelector(managedSelector)) {
                return false;
            }
            Object key = readField(endPoint, "_key");
            Object channel = readField(endPoint, "_channel");
            if (!(key instanceof java.nio.channels.SelectionKey) || channel == null) {
                return false;
            }
            java.nio.channels.SelectionKey selectionKey = (java.nio.channels.SelectionKey) key;
            Object nioSelector = readField(managedSelector, "_selector");
            return selectionKey.channel() == channel && nioSelector != null && selectionKey.selector() == nioSelector;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Object readField(Object obj, String fieldName) throws Exception {
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    private static boolean isAllowedJettyAcceptorTask(Object task) {
        if (task == null || !"org.eclipse.jetty.server.AbstractConnector$Acceptor".equals(task.getClass().getName())) {
            return false;
        }
        try {
            Object connector = readField(task, "this$0");
            return connector != null && ALLOWED_JETTY_CONNECTOR_CLASSES.contains(connector.getClass().getName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isJettyPoolSink(String sinkName) {
        return "org.eclipse.jetty.util.thread.QueuedThreadPool".equals(sinkName)
                || "org.eclipse.jetty.util.thread.ExecutorThreadPool".equals(sinkName)
                || "org.eclipse.jetty.util.thread.MonitoredQueuedThreadPool".equals(sinkName)
                || "org.eclipse.jetty.util.thread.ReservedThreadExecutor".equals(sinkName)
                || "org.eclipse.jetty.util.thread.TryExecutor$NoTryExecutor".equals(sinkName);
    }

    private static boolean isSkippedServerSinkFrame(String cn, String mn, String sinkClassName) {
        if (sinkClassName != null) {
            if (sinkClassName.equals(cn)) {
                // Keep WorkerThread#run visible so already-admitted ParseTimeoutUpdater#run
                // re-arms resolve to WorkerThread#run (whereas direct app calls to
                // ParseTimeoutUpdater#run resolve to the app caller and fail closed).
                if ("org.xnio.nio.WorkerThread".equals(sinkClassName) && "run".equals(mn)) {
                    return false;
                }
                if ("org.eclipse.jetty.util.thread.TimerScheduler".equals(sinkClassName) && "run".equals(mn)) {
                    return false;
                }
                return true;
            }
            if ("org.xnio.nio.WorkerThread".equals(sinkClassName)
                    && ("io.undertow.util.WorkerUtils".equals(cn)
                            || "io.undertow.server.protocol.ParseTimeoutUpdater".equals(cn)
                            || "io.undertow.util.ConnectionUtils".equals(cn))) {
                return true;
            }
            if (isJettyPoolSink(sinkClassName)) {
                if ("org.eclipse.jetty.util.thread.strategy.EatWhatYouKill".equals(cn)
                        || "org.eclipse.jetty.util.thread.strategy.AdaptiveExecutionStrategy".equals(cn)) {
                    return true;
                }
                if ("execute".equals(mn)
                        && ("org.eclipse.jetty.io.SelectorManager".equals(cn)
                                || "org.eclipse.jetty.server.HttpChannel".equals(cn)
                                || "org.eclipse.jetty.ee10.servlet.ServletChannel".equals(cn)
                                || "org.eclipse.jetty.ee11.servlet.ServletChannel".equals(cn)
                                || "org.eclipse.jetty.server.handler.ContextHandler$ScopedContext".equals(cn)
                                || "org.eclipse.jetty.server.Server$ServerContext".equals(cn)
                                || "org.eclipse.jetty.util.VirtualThreads".equals(cn))) {
                    return true;
                }
            }
        }
        return isSkippedCallerFrame(cn, false, null);
    }

    // Walks the current thread's stack (lazily via JDK 9+ StackWalker, or via
    // Thread.getStackTrace() on JDK 8) to find the first caller outside the
    // sink bridge, Keploy's own RequestGate/SinkAllowlist, and the JDK sink
    // wrapper methods themselves (e.g. ThreadPoolExecutor.addWorker -> execute,
    // AbstractExecutorService.submit -> execute, Timer.schedule -> sched).
    // Reflection (java.lang.reflect.Method.invoke) and MethodHandles are NEVER
    // skipped — they return their own class name, which is NOT in any allowlist,
    // so reflective/MethodHandle dispatch fails closed by construction.
    private static String firstExternalCaller(final boolean skipVirtualThreadFrames, final String skipClassName) {
        if (STACK_WALKER != null && STACK_WALKER_WALK != null && STACK_FRAME_GET_CLASS_NAME != null) {
            try {
                Function<Stream<?>, String> finder = new Function<Stream<?>, String>() {
                    @Override
                    public String apply(Stream<?> stream) {
                        final boolean[] seenSelf = {false};
                        Optional<String> found = stream
                                .map(SinkAllowlist::frameClassName)
                                .filter(cn -> {
                                    if (cn == null) {
                                        return false;
                                    }
                                    if (!seenSelf[0]) {
                                        if ("io.keploy.dedup.SinkAllowlist".equals(cn)) {
                                            seenSelf[0] = true;
                                        }
                                        return false;
                                    }
                                    return !isSkippedCallerFrame(cn, skipVirtualThreadFrames, skipClassName);
                                })
                                .findFirst();
                        return found.orElse(null);
                    }
                };
                return (String) STACK_WALKER_WALK.invoke(STACK_WALKER, finder);
            } catch (Throwable ignored) {
                // Fall back to getStackTrace below.
            }
        }
        StackTraceElement[] frames = Thread.currentThread().getStackTrace();
        for (int i = 1; i < frames.length; i++) {
            String cn = frames[i].getClassName();
            if (!isSkippedCallerFrame(cn, skipVirtualThreadFrames, skipClassName)) {
                return cn;
            }
        }
        return null;
    }

    private static String frameClassName(Object stackFrame) {
        try {
            return (String) STACK_FRAME_GET_CLASS_NAME.invoke(stackFrame);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String frameClassAndMethod(Object stackFrame) {
        try {
            String cn = (String) STACK_FRAME_GET_CLASS_NAME.invoke(stackFrame);
            String mn = (String) STACK_FRAME_GET_METHOD_NAME.invoke(stackFrame);
            return cn != null && mn != null ? (cn + "#" + mn) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean isSkippedCallerFrame(String cn, boolean skipVirtualThreadFrames, String skipClassName) {
        return (skipClassName != null && skipClassName.equals(cn))
                || "io.keploy.dedup.bootstrap.KeploySinkBridge".equals(cn)
                || "io.keploy.dedup.SinkAllowlist".equals(cn)
                || "io.keploy.dedup.SinkAllowlist$1".equals(cn)
                || "io.keploy.dedup.SinkAllowlist$2".equals(cn)
                || "io.keploy.dedup.RequestGate".equals(cn)
                || "io.keploy.dedup.JdkSinkHandler".equals(cn)
                || "io.keploy.dedup.JdkSinkBootstrap".equals(cn)
                || "java.lang.Thread".equals(cn)
                || "java.lang.System$2".equals(cn)
                || "jdk.internal.vm.ThreadContainers".equals(cn)
                || "jdk.internal.vm.SharedThreadContainer".equals(cn)
                || (skipVirtualThreadFrames && ("java.lang.VirtualThread".equals(cn)
                        || "java.lang.ThreadBuilders$VirtualThreadBuilder".equals(cn)
                        || "java.lang.ThreadBuilders$PlatformThreadBuilder".equals(cn)
                        || "java.lang.ThreadBuilders$BaseThreadBuilder".equals(cn)))
                || "java.util.concurrent.ThreadPoolExecutor".equals(cn)
                || "java.util.concurrent.ThreadPoolExecutor$Worker".equals(cn)
                || "java.util.concurrent.ScheduledThreadPoolExecutor".equals(cn)
                || "java.util.concurrent.AbstractExecutorService".equals(cn)
                || "java.util.concurrent.Executors$DelegatedExecutorService".equals(cn)
                || "java.util.concurrent.Executors$FinalizableDelegatedExecutorService".equals(cn)
                || "java.util.concurrent.Executors$DelegatedScheduledExecutorService".equals(cn)
                || "java.util.concurrent.ForkJoinPool".equals(cn)
                || "java.util.concurrent.ForkJoinPool$WorkQueue".equals(cn)
                || "java.util.concurrent.ForkJoinTask".equals(cn)
                || "java.util.concurrent.CompletableFuture".equals(cn)
                || "java.util.Timer".equals(cn);
    }
}

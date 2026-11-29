package org.example.servers;

import io.undertow.Handlers;
import io.undertow.Undertow;
import io.undertow.servlet.Servlets;
import io.undertow.servlet.api.DeploymentInfo;
import io.undertow.servlet.api.DeploymentManager;
import io.undertow.servlet.api.ListenerInfo;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import javax.servlet.http.HttpSessionAttributeListener;
import javax.servlet.http.HttpSessionBindingEvent;
import javax.servlet.http.HttpSessionBindingListener;
import javax.servlet.http.HttpSessionEvent;
import javax.servlet.http.HttpSessionListener;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.servlet.ServletContextHandler;
import org.eclipse.jetty.servlet.ServletHolder;

/**
 * Minimal embedded Tomcat 9 / Jetty 9.4 / Undertow 2.2 app used by
 * {@code SessionListenerHookTest} to test background HTTP session expiry
 * listeners vs synchronous in-request invalidation vs listener-free expiry.
 */
public final class SessionExpiryApp {

    private static volatile CountDownLatch destroyedLatch = new CountDownLatch(1);
    private static final AtomicInteger DESTROYED_COUNT = new AtomicInteger();
    private static final AtomicInteger REMOVED_COUNT = new AtomicInteger();
    private static final AtomicInteger UNBOUND_COUNT = new AtomicInteger();

    public static final class AppSessionListener implements HttpSessionListener {
        @Override
        public void sessionCreated(HttpSessionEvent se) {
        }

        @Override
        public void sessionDestroyed(HttpSessionEvent se) {
            SessionExpiryTail.hit();
            DESTROYED_COUNT.incrementAndGet();
            destroyedLatch.countDown();
        }
    }

    public static final class AppSessionAttrListener implements HttpSessionAttributeListener {
        @Override
        public void attributeAdded(HttpSessionBindingEvent event) {
        }

        @Override
        public void attributeRemoved(HttpSessionBindingEvent event) {
            SessionExpiryTail.hit();
            REMOVED_COUNT.incrementAndGet();
        }

        @Override
        public void attributeReplaced(HttpSessionBindingEvent event) {
        }
    }

    public static final class AppBindingValue implements HttpSessionBindingListener {
        @Override
        public void valueBound(HttpSessionBindingEvent event) {
        }

        @Override
        public void valueUnbound(HttpSessionBindingEvent event) {
            SessionExpiryTail.hit();
            UNBOUND_COUNT.incrementAndGet();
            destroyedLatch.countDown();
        }
    }

    public static final class AppServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String path = req.getPathInfo();
            if (path == null) {
                path = req.getServletPath();
            }
            if ("/clean".equals(path)) {
                writeOk(resp, "ok");
                return;
            }
            if ("/create-session".equals(path)) {
                int ttl = parseInt(req.getParameter("ttl"), 1);
                boolean bind = !"false".equals(req.getParameter("bind"));
                destroyedLatch = new CountDownLatch(1);
                HttpSession session = req.getSession(true);
                session.setMaxInactiveInterval(ttl);
                if (bind) {
                    session.setAttribute("binding", new AppBindingValue());
                } else {
                    session.setAttribute("plain", "value");
                }
                writeOk(resp, "ok");
                return;
            }
            if ("/invalidate-sync".equals(path)) {
                HttpSession session = req.getSession(true);
                session.setAttribute("binding", new AppBindingValue());
                session.invalidate();
                writeOk(resp, "ok");
                return;
            }
            if ("/sleep".equals(path)) {
                long ms = parseLong(req.getParameter("ms"), 2500L);
                boolean waitExpiry = "true".equals(req.getParameter("waitExpiry"));
                try {
                    if (waitExpiry) {
                        destroyedLatch.await(ms, TimeUnit.MILLISECONDS);
                        // Give the container a brief moment to finish attribute/unbind callbacks too.
                        Thread.sleep(50L);
                    } else {
                        Thread.sleep(ms);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                writeOk(resp, "ok");
                return;
            }
            if ("/counts".equals(path)) {
                writeOk(resp, DESTROYED_COUNT.get() + "," + REMOVED_COUNT.get() + "," + UNBOUND_COUNT.get());
                return;
            }
            resp.setStatus(404);
            writeOk(resp, "not-found:" + path);
        }
    }

    private static void writeOk(HttpServletResponse resp, String body) throws IOException {
        byte[] bytes = body.getBytes("UTF-8");
        resp.setContentType("text/plain");
        resp.setContentLength(bytes.length);
        resp.getOutputStream().write(bytes);
    }

    private static int parseInt(String value, int fallback) {
        if (value == null || value.isEmpty()) {
            return fallback;
        }
        return Integer.parseInt(value);
    }

    private static long parseLong(String value, long fallback) {
        if (value == null || value.isEmpty()) {
            return fallback;
        }
        return Long.parseLong(value);
    }

    public static void main(String[] args) throws Exception {
        String serverKind = args.length > 0 ? args[0] : "tomcat";
        boolean withListeners = args.length <= 1 || !"none".equals(args[1]);
        int port;
        if ("tomcat".equals(serverKind)) {
            port = startTomcat(withListeners);
        } else if ("jetty".equals(serverKind)) {
            port = startJetty(withListeners);
        } else if ("undertow".equals(serverKind)) {
            port = startUndertow(withListeners);
        } else {
            throw new IllegalArgumentException("Unknown server: " + serverKind);
        }
        System.out.println("PORT " + port);
        System.out.flush();
        Thread.sleep(Long.MAX_VALUE);
    }

    private static int startTomcat(boolean withListeners) throws Exception {
        Tomcat tomcat = new Tomcat();
        File base = Files.createTempDirectory("keploy-sess-tomcat").toFile();
        base.deleteOnExit();
        tomcat.setBaseDir(base.getAbsolutePath());
        tomcat.setPort(0);
        tomcat.getConnector();
        tomcat.getEngine().setBackgroundProcessorDelay(1);
        Context ctx = tomcat.addContext("", base.getAbsolutePath());
        ctx.setBackgroundProcessorDelay(1);
        if (withListeners) {
            ctx.addApplicationListener(AppSessionListener.class.getName());
            ctx.addApplicationListener(AppSessionAttrListener.class.getName());
        }
        Tomcat.addServlet(ctx, "app", new AppServlet());
        ctx.addServletMappingDecoded("/*", "app");
        tomcat.start();
        return tomcat.getConnector().getLocalPort();
    }

    private static int startJetty(boolean withListeners) throws Exception {
        Server server = new Server();
        ServerConnector connector = new ServerConnector(server);
        connector.setPort(0);
        server.addConnector(connector);
        ServletContextHandler ctx = new ServletContextHandler(ServletContextHandler.SESSIONS);
        ctx.setContextPath("/");
        if (withListeners) {
            ctx.getSessionHandler().addEventListener(new AppSessionListener());
            ctx.getSessionHandler().addEventListener(new AppSessionAttrListener());
        }
        ctx.addServlet(new ServletHolder(new AppServlet()), "/*");
        server.setHandler(ctx);
        server.start();
        if (server.getSessionIdManager() != null && server.getSessionIdManager().getSessionHouseKeeper() != null) {
            server.getSessionIdManager().getSessionHouseKeeper().setIntervalSec(1L);
        }
        return connector.getLocalPort();
    }

    private static int startUndertow(boolean withListeners) throws Exception {
        DeploymentInfo di = Servlets.deployment()
                .setClassLoader(SessionExpiryApp.class.getClassLoader())
                .setContextPath("/")
                .setDeploymentName("sess-expiry.war")
                .setDefaultSessionTimeout(1)
                .addServlet(Servlets.servlet("app", AppServlet.class).addMapping("/*"));
        if (withListeners) {
            di.addListener(new ListenerInfo(AppSessionListener.class));
            di.addListener(new ListenerInfo(AppSessionAttrListener.class));
        }
        DeploymentManager manager = Servlets.defaultContainer().addDeployment(di);
        manager.deploy();
        Undertow undertow = Undertow.builder()
                .addHttpListener(0, "127.0.0.1")
                .setHandler(Handlers.path().addPrefixPath("/", manager.start()))
                .build();
        undertow.start();
        InetSocketAddress addr = (InetSocketAddress) undertow.getListenerInfo().get(0).getAddress();
        return addr.getPort();
    }
}

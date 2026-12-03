#!/usr/bin/env bash
# Smoke test keploy-sdk.jar's embedded JaCoCo 0.8.16 agent on a real JDK 27 app
# (class-file major version 71).
#
# Compiles a small branching app with the active JDK's javac, asserts the
# compiled class header is major 71 (Java 27), runs it with ONLY
# `-javaagent:keploy-sdk.jar` (embedded JaCoCo, matching k8s-proxy's replay
# injection), and verifies:
#   1. INDEX reports jacoco="embedded" and jacocoVersion="0.8.16";
#   2. two calls along the same branch produce identical non-empty probe sets
#      (dedup candidate);
#   3. a call along a different branch produces a distinct non-empty probe set.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
module_dir="${repo_root}/keploy-sdk"
agent_jar="${KEPLOY_SDK_JAR:-}"
if [[ -z "${agent_jar}" && -d "${module_dir}/target" ]]; then
  agent_jar="$(find "${module_dir}/target" -maxdepth 1 -type f -name 'keploy-sdk-*.jar' \
    ! -name 'original-*' ! -name '*-sources.jar' ! -name '*-javadoc.jar' | sort | head -n 1)"
fi

if [[ -z "${agent_jar}" || ! -f "${agent_jar}" ]]; then
  echo "Missing agent jar under ${module_dir}/target (run mvn -B -DskipTests package first)" >&2
  exit 1
fi

work_dir="$(mktemp -d)"
cleanup() {
  rm -rf "${work_dir}"
  rm -f /tmp/coverage_control.sock /tmp/coverage_data.sock
}
trap cleanup EXIT

mkdir -p "${work_dir}/src/smoke27" "${work_dir}/classes"

cat > "${work_dir}/src/smoke27/BranchApp.java" <<'JAVA'
package smoke27;

final class BranchApp {
    private BranchApp() {}

    static int branchA(int n) {
        int acc = 0;
        for (int i = 0; i <= n; i++) {
            acc += i;
        }
        return acc;
    }

    static int branchB(int n) {
        int acc = 1;
        for (int i = 1; i <= n; i++) {
            acc *= i;
        }
        return acc;
    }
}
JAVA

cat > "${work_dir}/src/smoke27/Jdk27SmokeHarness.java" <<'JAVA'
package smoke27;

import org.newsclub.net.unix.AFUNIXServerSocket;
import org.newsclub.net.unix.AFUNIXSocket;
import org.newsclub.net.unix.AFUNIXSocketAddress;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

public final class Jdk27SmokeHarness {
    private static final File CONTROL_SOCKET = new File("/tmp/coverage_control.sock");
    private static final File DATA_SOCKET = new File("/tmp/coverage_data.sock");

    public static void main(String[] args) throws Exception {
        Path classFile = Paths.get(args[0]);
        byte[] header = Files.readAllBytes(classFile);
        int major = ((header[6] & 0xFF) << 8) | (header[7] & 0xFF);
        if (major != 71) {
            throw new IllegalStateException("expected Java 27 class major 71, got " + major);
        }

        if (DATA_SOCKET.exists() && !DATA_SOCKET.delete()) {
            throw new IllegalStateException("failed to delete " + DATA_SOCKET);
        }
        final BlockingQueue<String> records = new LinkedBlockingQueue<>();
        final CountDownLatch receiverBound = new CountDownLatch(1);
        Thread receiver = new Thread(() -> {
            try (AFUNIXServerSocket server = AFUNIXServerSocket.newInstance()) {
                server.bind(AFUNIXSocketAddress.of(DATA_SOCKET), 8);
                receiverBound.countDown();
                for (;;) {
                    try (AFUNIXSocket socket = server.accept()) {
                        records.add(readAll(socket.getInputStream()));
                    }
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        }, "jdk27-smoke-receiver");
        receiver.setDaemon(true);
        receiver.start();

        if (!receiverBound.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("timed out waiting for receiver to bind " + DATA_SOCKET);
        }

        command("START test-set-0/a1", true);
        if (BranchApp.branchA(5) != 15) {
            throw new IllegalStateException("branchA returned wrong value");
        }
        command("END test-set-0/a1", false);

        String first = next(records);
        String indexReport = null;
        String covA1 = first;
        if (first.startsWith("{\"kind\":\"index\",")) {
            indexReport = first;
            covA1 = next(records);
        }
        if (indexReport == null
                || !indexReport.contains("\"jacoco\":\"embedded\"")
                || !indexReport.contains("\"jacocoVersion\":\"0.8.16\"")) {
            throw new IllegalStateException("expected embedded JaCoCo 0.8.16 INDEX report, got: " + indexReport);
        }

        command("START test-set-0/a2", false);
        if (BranchApp.branchA(5) != 15) {
            throw new IllegalStateException("branchA returned wrong value");
        }
        command("END test-set-0/a2", false);
        String covA2 = next(records);

        command("START test-set-0/b1", false);
        if (BranchApp.branchB(5) != 120) {
            throw new IllegalStateException("branchB returned wrong value");
        }
        command("END test-set-0/b1", false);
        String covB1 = next(records);

        String probesA1 = extractBranchAppProbes(covA1);
        String probesA2 = extractBranchAppProbes(covA2);
        String probesB1 = extractBranchAppProbes(covB1);
        if (probesA1.isEmpty() || probesA2.isEmpty() || probesB1.isEmpty()) {
            throw new IllegalStateException("missing smoke27/BranchApp probes: a1=" + covA1 + " a2=" + covA2 + " b1=" + covB1);
        }
        if (!probesA1.equals(probesA2)) {
            throw new IllegalStateException("identical branchA calls produced different probes: " + probesA1 + " vs " + probesA2);
        }
        if (probesA1.equals(probesB1)) {
            throw new IllegalStateException("distinct branchA and branchB calls produced identical probes: " + probesA1);
        }
        if (covA1.contains("\"classMismatch\"") || covA2.contains("\"classMismatch\"") || covB1.contains("\"classMismatch\"")) {
            throw new IllegalStateException("unexpected classMismatch on Java 27 app: " + covA1 + " / " + covB1);
        }
        System.out.println("smoke-jdk27: PASS (class major=" + major + ", jacocoVersion=0.8.16, a1==a2=" + probesA1 + ", b1=" + probesB1 + ")");
    }

    private static String extractBranchAppProbes(String json) {
        String key = "\"smoke27/BranchApp\":[";
        int start = json.indexOf(key);
        if (start < 0) {
            return "";
        }
        int end = json.indexOf(']', start + key.length());
        if (end < 0) {
            return "";
        }
        return json.substring(start + key.length(), end);
    }

    private static void command(String cmd, boolean wantWindowCut) throws Exception {
        try (AFUNIXSocket socket = AFUNIXSocket.newInstance()) {
            socket.connect(AFUNIXSocketAddress.of(CONTROL_SOCKET), 3000);
            socket.setSoTimeout(5000);
            OutputStream output = socket.getOutputStream();
            output.write((cmd + "\n").getBytes(StandardCharsets.UTF_8));
            output.flush();
            String ack = readAll(socket.getInputStream());
            String pattern = "^ACK proto=3 caps=windowCut=" + wantWindowCut
                    + ",contaminated=true,classMismatch=true,background=(true|false),ackId=true,asyncExecutors="
                    + (wantWindowCut ? "(true|false)" : "false")
                    + ",listenerContamination=(true|false)\\n$";
            if (!ack.matches(pattern)) {
                throw new IllegalStateException("unexpected ACK for " + cmd + " (wantWindowCut="
                        + wantWindowCut + "): " + ack);
            }
        }
    }

    private static String next(BlockingQueue<String> records) throws InterruptedException {
        String r = records.poll(10, TimeUnit.SECONDS);
        if (r == null) {
            throw new IllegalStateException("timed out waiting for coverage record");
        }
        return r;
    }

    private static String readAll(InputStream input) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int n;
        while ((n = input.read(buf)) != -1) {
            output.write(buf, 0, n);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }
}
JAVA

javac -cp "${agent_jar}" -d "${work_dir}/classes" \
  "${work_dir}/src/smoke27/BranchApp.java" \
  "${work_dir}/src/smoke27/Jdk27SmokeHarness.java"

rm -f /tmp/coverage_control.sock /tmp/coverage_data.sock
timeout 180 java \
  -javaagent:"${agent_jar}" \
  -cp "${work_dir}/classes:${agent_jar}" \
  smoke27.Jdk27SmokeHarness "${work_dir}/classes/smoke27/BranchApp.class"

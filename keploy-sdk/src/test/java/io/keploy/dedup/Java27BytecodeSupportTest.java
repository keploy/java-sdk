package io.keploy.dedup;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jacoco.core.internal.data.CRC64;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Guards JaCoCo 0.8.16 / ASM 9.11.1 bytecode support for Java 27 (class-file major 71).
 *
 * <p>Synthesizes a real major-71 class file with branching instructions and line numbers so
 * this test runs on every JDK in the build matrix (8, 11, 17, 21, ...) while exercising
 * {@link BuildTable}, {@link CoverageReporter}, and ASM {@link ClassReader} on Java 27 bytecode.
 */
public class Java27BytecodeSupportTest {

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private static byte[] java27BranchingClass(String internalName) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V27, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, internalName, null, "java/lang/Object", null);
        cw.visitSource("Jdk27Sample.java", null);

        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        Label initLine = new Label();
        init.visitLabel(initLine);
        init.visitLineNumber(4, initLine);
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        // static int classify(int x) { if (x > 0) return x + 1; return -x; }
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "classify", "(I)I", null, null);
        mv.visitCode();
        Label l10 = new Label();
        Label elseLbl = new Label();
        mv.visitLabel(l10);
        mv.visitLineNumber(10, l10);
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitJumpInsn(Opcodes.IFLE, elseLbl);
        Label l11 = new Label();
        mv.visitLabel(l11);
        mv.visitLineNumber(11, l11);
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitLabel(elseLbl);
        mv.visitLineNumber(13, elseLbl);
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitInsn(Opcodes.INEG);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    public void jacocoVersionAndAsmCeilingMatch0816() {
        assertEquals("0.8.16", IndexReport.Analyzer.JACOCO);
        assertEquals(71, Opcodes.V27);
        assertEquals(72, Opcodes.V28);
    }

    @Test
    public void buildTableAndCoverageReporterAnalyzeJava27ClassFiles() throws Exception {
        final String vmName = "com/example/jdk27/Jdk27Sample";
        byte[] classBytes = java27BranchingClass(vmName);

        // Confirm the synthesized header is actually Java 27 (class-file major 71).
        int major = ((classBytes[6] & 0xFF) << 8) | (classBytes[7] & 0xFF);
        assertEquals(71, major);

        // ASM ClassReader reads the major-71 class cleanly.
        assertEquals(vmName, new ClassReader(classBytes).getClassName());

        // BuildTable maps lines, branches, and probes for major-71 bytecode with 0 unmeasured classes.
        BuildTableTest.Collect tableOut = new BuildTableTest.Collect();
        BuildTableTest.Collect probesOut = new BuildTableTest.Collect();
        List<BuildTable.ClassFile> files = Collections.singletonList(new BuildTable.ClassFile(vmName, classBytes));
        BuildTable.Summary summary = BuildTable.write(files, tableOut, probesOut);
        assertEquals(1, summary.records);
        assertEquals(0, summary.notMeasured);
        assertEquals(0, summary.noLines);
        assertEquals(1, tableOut.records.size());
        assertEquals(1, probesOut.records.size());

        JsonObject unit = JsonParser.parseString(tableOut.records.get(0)).getAsJsonObject();
        assertEquals("ok", unit.get("state").getAsString());
        assertEquals("c:" + vmName, unit.get("id").getAsString());

        JsonObject probeRec = JsonParser.parseString(probesOut.records.get(0)).getAsJsonObject();
        int probeCount = probeRec.getAsJsonArray("probes").size();
        assertTrue("expected probes for Java 27 branching class, got " + probeCount, probeCount >= 3);

        // CoverageReporter reconstructs line + branch coverage from fired probes on the major-71 class.
        File classesDir = tmp.newFolder("classes");
        Path classFile = classesDir.toPath().resolve(vmName + ".class");
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, classBytes);

        String hexId = String.format("%016x", CRC64.classId(classBytes));
        StringBuilder allProbes = new StringBuilder("[");
        for (int i = 0; i < probeCount; i++) {
            if (i > 0) {
                allProbes.append(',');
            }
            allProbes.append(i);
        }
        allProbes.append(']');

        Path unionFile = tmp.newFile("union.json").toPath();
        Files.write(unionFile, ("{\"" + vmName + "\":" + allProbes + "}").getBytes(StandardCharsets.UTF_8));
        Path manifestFile = tmp.newFile("manifest.json").toPath();
        Files.write(manifestFile,
                ("{\"" + vmName + "\":{\"id\":\"" + hexId + "\",\"probeCount\":" + probeCount + "}}")
                        .getBytes(StandardCharsets.UTF_8));

        CoverageReporter.CoverageResult res = CoverageReporter.compute(classesDir.toPath(), unionFile, manifestFile);
        assertEquals(1, res.classCount);
        assertEquals(1, res.hitClassCount);
        assertTrue("expected lineTotal > 0, got " + res.lineTotal, res.lineTotal > 0);
        assertEquals(res.lineTotal, res.lineCovered);
        assertTrue("expected branchTotal >= 2, got " + res.branchTotal, res.branchTotal >= 2);
        assertEquals(res.branchTotal, res.branchCovered);
    }
}

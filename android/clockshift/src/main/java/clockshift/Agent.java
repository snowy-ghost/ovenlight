package clockshift;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.time.Clock;
import java.time.Instant;
import org.objectweb.asm.*;

/**
 * Moves java.time's system clock ahead by the days its argument names, so the JVM tests run on a
 * later day: Clock.currentInstant (Instant.now, LocalDate.now and the rest) and SystemClock.millis
 * return that much later. System.currentTimeMillis and file times stay as they are.
 */
public class Agent {
    public static void premain(String days, Instrumentation inst) throws Exception {
        long seconds = Long.parseLong(days) * 86_400L;
        inst.addTransformer(new ClassFileTransformer() {
            public byte[] transform(Module m, ClassLoader l, String name, Class<?> c, ProtectionDomain d, byte[] bytes) {
                if (!name.equals("java/time/Clock") && !name.equals("java/time/Clock$SystemClock")) return null;
                ClassReader reader = new ClassReader(bytes);
                ClassWriter writer = new ClassWriter(reader, 0);
                reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                    public MethodVisitor visitMethod(int access, String method, String desc, String sig, String[] ex) {
                        MethodVisitor mv = super.visitMethod(access, method, desc, sig, ex);
                        boolean instant = name.equals("java/time/Clock") && method.equals("currentInstant") && desc.equals("()Ljava/time/Instant;");
                        boolean millis = name.equals("java/time/Clock$SystemClock") && method.equals("millis") && desc.equals("()J");
                        if (!instant && !millis) return mv;
                        return new MethodVisitor(Opcodes.ASM9, mv) {
                            public void visitInsn(int op) {
                                if (instant && op == Opcodes.ARETURN) {
                                    super.visitLdcInsn(seconds);
                                    super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/time/Instant", "plusSeconds", "(J)Ljava/time/Instant;", false);
                                }
                                if (millis && op == Opcodes.LRETURN) {
                                    super.visitLdcInsn(seconds * 1000);
                                    super.visitInsn(Opcodes.LADD);
                                }
                                super.visitInsn(op);
                            }

                            public void visitMaxs(int stack, int locals) { super.visitMaxs(stack + 4, locals); }
                        };
                    }
                }, 0);
                return writer.toByteArray();
            }
        }, true);
        inst.retransformClasses(Clock.class, Class.forName("java.time.Clock$SystemClock"));
        long real = System.currentTimeMillis() / 1000;
        if (Math.abs(Instant.now().getEpochSecond() - real - seconds) > 60 || Math.abs(Clock.systemUTC().millis() / 1000 - real - seconds) > 60) {
            System.err.println("clockshift failed: Instant.now() and Clock.millis() didn't move " + days + " days ahead, so this JDK's java.time.Clock no longer has the methods the agent rewrites.");
            System.exit(1);
        }
    }
}

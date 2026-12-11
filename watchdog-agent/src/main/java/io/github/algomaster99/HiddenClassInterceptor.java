package io.github.algomaster99;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.lang.invoke.MethodHandles;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Hidden classes (JDK 15+) and VM-anonymous classes (JDK 16 and older) never reach a {@link ClassFileTransformer}. This
 * transformer instruments the public APIs that define them from bytes the caller supplies, so that each one passes the
 * bytes to {@link Terminator#checkHiddenClass} before it defines the class:
 *
 * <ul>
 *   <li>{@code MethodHandles.Lookup#defineHiddenClass} and {@code #defineHiddenClassWithClassData} (JDK 15+),
 *   <li>{@code sun.misc.Unsafe#defineAnonymousClass} (JDK 16 and older).
 * </ul>
 *
 * The JDK spins lambda forms and species through internal methods that this does not instrument. The JDK classes that
 * do call these APIs, with bytecode they generate themselves, are listed in {@link #JDK_GENERATORS}.
 */
final class HiddenClassInterceptor implements ClassFileTransformer {
    private static final String LOOKUP = "java/lang/invoke/MethodHandles$Lookup";
    private static final String UNSAFE = "sun/misc/Unsafe";
    private static final String CHECK_DESCRIPTOR = "(Ljava/lang/Class;[B)V";

    /**
     * JDK classes that call the instrumented APIs to define bytecode they generate themselves, as found in JDK 11, 17,
     * 21 and 25.
     */
    private static final Set<String> JDK_GENERATORS = Set.of(
            // JDK 17: lambdas and method references
            "java.lang.invoke.InnerClassLambdaMetafactory",
            // JDK 25: pattern matching for switch
            "java.lang.runtime.SwitchBootstraps",
            // JDK 21+: downcalls through the Foreign Function & Memory API
            "jdk.internal.foreign.abi.BindingSpecializer");

    // Created with this class, which install() loads before the watchdog's transformer is added, so that the
    // transformer does not check it.
    private static final CallerIsJdkGenerator CALLER_IS_JDK_GENERATOR = new CallerIsJdkGenerator();

    private HiddenClassInterceptor() {}

    static void install(Instrumentation inst) {
        inst.addTransformer(new HiddenClassInterceptor(), true);
        // Classes loaded from now on are instrumented as they load; the ones already loaded must be retransformed.
        List<Class<?>> loaded = new ArrayList<>();
        for (Class<?> clazz : inst.getAllLoadedClasses()) {
            if (isInterceptedApi(clazz)) {
                loaded.add(clazz);
            }
        }
        try {
            inst.retransformClasses(loaded.toArray(new Class<?>[0]));
        } catch (UnmodifiableClassException e) {
            throw new IllegalStateException("Could not instrument the APIs that define hidden classes", e);
        }
    }

    private static boolean isInterceptedApi(Class<?> clazz) {
        return clazz == MethodHandles.Lookup.class || clazz.getName().equals("sun.misc.Unsafe");
    }

    /**
     * Whether the instrumented API was called by a JDK class that defines bytecode it generated itself. The stack is
     * the check, the intercepted API, and then its caller; frames of reflection and of method handles are skipped.
     */
    static boolean isCalledByJdkGenerator() {
        return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                .walk(CALLER_IS_JDK_GENERATOR);
    }

    /**
     * A class rather than a lambda: on JDK 17, the JDK defines every lambda through the intercepted API, so linking a
     * lambda here would re-enter the check before the lambda exists.
     */
    private static final class CallerIsJdkGenerator implements Function<Stream<StackWalker.StackFrame>, Boolean> {
        @Override
        public Boolean apply(Stream<StackWalker.StackFrame> frames) {
            Iterator<StackWalker.StackFrame> iterator = frames.iterator();
            while (iterator.hasNext()) {
                if (isInterceptedApi(iterator.next().getDeclaringClass())) {
                    break;
                }
            }
            while (iterator.hasNext()) {
                Class<?> caller = iterator.next().getDeclaringClass();
                if (!isInterceptedApi(caller)) {
                    return caller.getModule() == Object.class.getModule() && JDK_GENERATORS.contains(caller.getName());
                }
            }
            return false;
        }
    }

    @Override
    public byte[] transform(
            Module module,
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        if (loader != null || !(LOOKUP.equals(className) || UNSAFE.equals(className))) {
            return null;
        }
        ClassReader reader = new ClassReader(classfileBuffer);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        reader.accept(
                new ClassVisitor(Opcodes.ASM9, writer) {
                    @Override
                    public MethodVisitor visitMethod(
                            int access, String name, String descriptor, String signature, String[] exceptions) {
                        MethodVisitor visitor = super.visitMethod(access, name, descriptor, signature, exceptions);
                        if (className.equals(LOOKUP)
                                && (name.equals("defineHiddenClass")
                                        || name.equals("defineHiddenClassWithClassData"))) {
                            // (byte[] bytes, ...): the host is the lookup class
                            return new CheckAtEntry(visitor, true, 1);
                        }
                        if (className.equals(UNSAFE) && name.equals("defineAnonymousClass")) {
                            // (Class<?> hostClass, byte[] data, Object[] cpPatches)
                            return new CheckAtEntry(visitor, false, 2);
                        }
                        return visitor;
                    }
                },
                0);
        return writer.toByteArray();
    }

    /**
     * Inserts, at the start of the method, the equivalent of
     *
     * <pre>{@code
     * MethodHandles.publicLookup()
     *         .findStatic(Class.forName("...Terminator", false, ClassLoader.getSystemClassLoader()),
     *                 "checkHiddenClass", MethodType.methodType(void.class, Class.class, byte[].class))
     *         .invokeExact(host, bytes);
     * }</pre>
     *
     * The instrumented classes are in JDK modules, which can neither see nor read the agent's classes, so the check is
     * found by name. A method handle, unlike {@code Method#invoke}, does not make the JDK generate an accessor class.
     */
    private static final class CheckAtEntry extends MethodVisitor {
        private final boolean hostIsLookupClass;
        private final int bytesSlot;

        CheckAtEntry(MethodVisitor visitor, boolean hostIsLookupClass, int bytesSlot) {
            super(Opcodes.ASM9, visitor);
            this.hostIsLookupClass = hostIsLookupClass;
            this.bytesSlot = bytesSlot;
        }

        @Override
        public void visitCode() {
            super.visitCode();
            visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "java/lang/invoke/MethodHandles",
                    "publicLookup",
                    "()L" + LOOKUP + ";",
                    false);
            visitLdcInsn(Terminator.class.getName());
            visitInsn(Opcodes.ICONST_0);
            visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "java/lang/ClassLoader",
                    "getSystemClassLoader",
                    "()Ljava/lang/ClassLoader;",
                    false);
            visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "java/lang/Class",
                    "forName",
                    "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;",
                    false);
            visitLdcInsn("checkHiddenClass");
            visitLdcInsn(Type.getMethodType(CHECK_DESCRIPTOR));
            visitMethodInsn(
                    Opcodes.INVOKEVIRTUAL,
                    LOOKUP,
                    "findStatic",
                    "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;",
                    false);
            if (hostIsLookupClass) {
                visitVarInsn(Opcodes.ALOAD, 0);
                visitMethodInsn(Opcodes.INVOKEVIRTUAL, LOOKUP, "lookupClass", "()Ljava/lang/Class;", false);
            } else {
                visitVarInsn(Opcodes.ALOAD, 1);
            }
            visitVarInsn(Opcodes.ALOAD, bytesSlot);
            visitMethodInsn(
                    Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandle", "invokeExact", CHECK_DESCRIPTOR, false);
        }
    }
}

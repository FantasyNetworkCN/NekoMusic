package com.neko.music.plugin.runtime;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.LocalVariablesSorter;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;

/**
 * 在目标方法入口与所有返回/异常路径插入分派调用。
 *
 * <p>转换不增加字段或方法，兼容 Instrumentation 的重转换限制；不修改原方法体，只在其前后插入
 * 可恢复的调用。</p>
 */
public final class PluginBytecodeTransformer implements ClassFileTransformer {

    private static final String DISPATCHER = Type.getInternalName(PluginMethodDispatcher.class);
    private static final Type ENTER_RESULT = Type.getType(PluginMethodDispatcher.EnterResult.class);
    private static final Type OBJECT = Type.getType(Object.class);
    private static final Type THROWABLE = Type.getType(Throwable.class);

    private final HookRegistry registry;

    public PluginBytecodeTransformer(HookRegistry registry) {
        this.registry = registry;
    }

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer)
            throws IllegalClassFormatException {
        if (className == null) {
            return null;
        }
        String owner = className.replace('/', '.');
        if (PluginRuntimeGuard.isReserved(owner) || !registry.hasHooksForClass(owner)) {
            return null;
        }
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            ClassWriter writer = new LoaderAwareClassWriter(reader, loader);
            reader.accept(new PluginClassVisitor(owner, writer), ClassReader.SKIP_FRAMES);
            return writer.toByteArray();
        } catch (Throwable e) {
            registry.recordInstrumentationError(owner, e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    private final class PluginClassVisitor extends ClassVisitor {

        private final String owner;
        private String superName;

        private PluginClassVisitor(String owner, ClassVisitor delegate) {
            super(Opcodes.ASM9, delegate);
            this.owner = owner;
        }

        @Override
        public void visit(int version, int access, String name, String signature,
                          String superName, String[] interfaces) {
            this.superName = superName;
            super.visit(version, access, name, signature, superName, interfaces);
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor,
                                         String signature, String[] exceptions) {
            MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
            if (delegate == null
                    || (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                    || !registry.hasHooksForMethod(owner, name, descriptor)) {
                return delegate;
            }
            return new PluginMethodVisitor(owner, superName, access, name, descriptor, delegate);
        }
    }

    private static final class PluginMethodVisitor extends LocalVariablesSorter {

        private record TryCatch(Label start, Label end, Label handler, String type) {
        }

        private final String owner;
        private final String superName;
        private final String methodName;
        private final String descriptor;
        private final Type[] argumentTypes;
        private final Type returnType;
        private final boolean constructor;
        private final boolean staticMethod;
        private final String key;
        private final Label tryStart = new Label();
        private final Label tryEnd = new Label();
        private final Label exceptionHandler = new Label();
        private final List<TryCatch> originalTryCatch = new ArrayList<>();

        private boolean started;
        private boolean adviceStarted;
        private int argumentsLocal;
        private int returnLocal;
        private int throwableLocal;

        private PluginMethodVisitor(String owner, String superName, int access, String methodName, String descriptor,
                                    MethodVisitor delegate) {
            super(Opcodes.ASM9, access, descriptor, delegate);
            this.owner = owner;
            this.superName = superName;
            this.methodName = methodName;
            this.descriptor = descriptor;
            this.argumentTypes = Type.getArgumentTypes(descriptor);
            this.returnType = Type.getReturnType(descriptor);
            this.constructor = "<init>".equals(methodName);
            this.staticMethod = (access & Opcodes.ACC_STATIC) != 0;
            this.key = owner + "#" + methodName + descriptor;
        }

        @Override
        public void visitCode() {
            super.visitCode();
        }

        @Override
        public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
            originalTryCatch.add(new TryCatch(start, end, handler, type));
        }

        @Override
        public void visitLabel(Label label) {
            ensureStarted();
            super.visitLabel(label);
        }

        @Override
        public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stack) {
            ensureStarted();
            super.visitFrame(type, numLocal, local, numStack, stack);
        }

        @Override
        public void visitLineNumber(int line, Label start) {
            ensureStarted();
            super.visitLineNumber(line, start);
        }

        @Override
        public void visitInsn(int opcode) {
            ensureStarted();
            switch (opcode) {
                case Opcodes.IRETURN, Opcodes.LRETURN, Opcodes.FRETURN,
                        Opcodes.DRETURN, Opcodes.ARETURN -> {
                    emitExit();
                    super.visitInsn(opcode);
                    return;
                }
                case Opcodes.RETURN -> {
                    emitVoidExit();
                    super.visitInsn(opcode);
                    return;
                }
                default -> super.visitInsn(opcode);
            }
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
            ensureStarted();
            super.visitIntInsn(opcode, operand);
        }

        @Override
        public void visitVarInsn(int opcode, int varIndex) {
            ensureStarted();
            super.visitVarInsn(opcode, varIndex);
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            ensureStarted();
            super.visitTypeInsn(opcode, type);
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            ensureStarted();
            super.visitFieldInsn(opcode, owner, name, descriptor);
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
            ensureStarted();
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
            if (constructor && !adviceStarted && opcode == Opcodes.INVOKESPECIAL
                    && "<init>".equals(name)
                    && (owner.equals(this.owner.replace('.', '/')) || owner.equals(superName))) {
                emitAdviceEntry(false);
                super.visitLabel(tryStart);
                adviceStarted = true;
            }
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor,
                                           org.objectweb.asm.Handle bootstrapMethodHandle,
                                           Object... bootstrapMethodArguments) {
            ensureStarted();
            super.visitInvokeDynamicInsn(name, descriptor, bootstrapMethodHandle, bootstrapMethodArguments);
        }

        @Override
        public void visitJumpInsn(int opcode, Label label) {
            ensureStarted();
            super.visitJumpInsn(opcode, label);
        }

        @Override
        public void visitLdcInsn(Object value) {
            ensureStarted();
            super.visitLdcInsn(value);
        }

        @Override
        public void visitIincInsn(int varIndex, int increment) {
            ensureStarted();
            super.visitIincInsn(varIndex, increment);
        }

        @Override
        public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
            ensureStarted();
            super.visitTableSwitchInsn(min, max, dflt, labels);
        }

        @Override
        public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
            ensureStarted();
            super.visitLookupSwitchInsn(dflt, keys, labels);
        }

        @Override
        public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
            ensureStarted();
            super.visitMultiANewArrayInsn(descriptor, numDimensions);
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            ensureStarted();
            if (!adviceStarted) {
                super.visitLabel(tryStart);
                adviceStarted = true;
            }
            super.visitLabel(tryEnd);
            super.visitLabel(exceptionHandler);
            super.visitVarInsn(Opcodes.ASTORE, throwableLocal);

            pushString(key);
            loadReceiver();
            super.visitVarInsn(Opcodes.ALOAD, argumentsLocal);
            super.visitVarInsn(Opcodes.ALOAD, throwableLocal);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, DISPATCHER, "error",
                    Type.getMethodDescriptor(THROWABLE, Type.getType(String.class), OBJECT,
                            Type.getType(Object[].class), THROWABLE), false);
            super.visitInsn(Opcodes.ATHROW);
            super.visitMaxs(maxStack, maxLocals);
        }

        private void ensureStarted() {
            if (started) {
                return;
            }
            started = true;

            for (TryCatch block : originalTryCatch) {
                super.visitTryCatchBlock(block.start(), block.end(), block.handler(), block.type());
            }
            super.visitTryCatchBlock(tryStart, tryEnd, exceptionHandler, null);

            argumentsLocal = newLocal(Type.getType(Object[].class));
            returnLocal = returnType.getSort() == Type.VOID ? -1 : newLocal(returnType);
            throwableLocal = newLocal(THROWABLE);

            if (!constructor) {
                emitAdviceEntry(true);
                super.visitLabel(tryStart);
                adviceStarted = true;
            }
        }

        private void emitAdviceEntry(boolean allowCancellation) {
            pushString(key);
            loadReceiver();
            emitArgumentsArray();
            super.visitVarInsn(Opcodes.ALOAD, argumentsLocal);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, DISPATCHER, "enter",
                    Type.getMethodDescriptor(ENTER_RESULT, Type.getType(String.class), OBJECT,
                            Type.getType(Object[].class)), false);
            if (!allowCancellation) {
                super.visitInsn(Opcodes.POP);
                writeBackArguments();
                return;
            }
            int enterResultLocal = newLocal(ENTER_RESULT);
            super.visitVarInsn(Opcodes.ASTORE, enterResultLocal);
            writeBackArguments();

            Label proceed = new Label();
            super.visitVarInsn(Opcodes.ALOAD, enterResultLocal);
            super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, Type.getInternalName(PluginMethodDispatcher.EnterResult.class),
                    "cancelled", "()Z", false);
            super.visitJumpInsn(Opcodes.IFEQ, proceed);
            emitCancelledReturn(enterResultLocal);
            super.visitLabel(proceed);
        }

        private void emitArgumentsArray() {
            pushInt(argumentTypes.length);
            super.visitTypeInsn(Opcodes.ANEWARRAY, Type.getInternalName(Object.class));
            super.visitVarInsn(Opcodes.ASTORE, argumentsLocal);
            int local = staticMethod ? 0 : 1;
            for (int i = 0; i < argumentTypes.length; i++) {
                Type type = argumentTypes[i];
                super.visitVarInsn(Opcodes.ALOAD, argumentsLocal);
                pushInt(i);
                super.visitVarInsn(type.getOpcode(Opcodes.ILOAD), local);
                box(type);
                super.visitInsn(Opcodes.AASTORE);
                local += type.getSize();
            }
        }

        private void writeBackArguments() {
            int local = staticMethod ? 0 : 1;
            for (int i = 0; i < argumentTypes.length; i++) {
                Type type = argumentTypes[i];
                super.visitVarInsn(Opcodes.ALOAD, argumentsLocal);
                pushInt(i);
                super.visitInsn(Opcodes.AALOAD);
                unbox(type);
                super.visitVarInsn(type.getOpcode(Opcodes.ISTORE), local);
                local += type.getSize();
            }
        }

        private void emitCancelledReturn(int enterResultLocal) {
            if (returnType.getSort() == Type.VOID) {
                super.visitInsn(Opcodes.RETURN);
                return;
            }
            super.visitVarInsn(Opcodes.ALOAD, enterResultLocal);
            super.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    Type.getInternalName(PluginMethodDispatcher.EnterResult.class),
                    "value", "()Ljava/lang/Object;", false);
            unbox(returnType);
            super.visitInsn(returnType.getOpcode(Opcodes.IRETURN));
        }

        private void emitVoidExit() {
            pushString(key);
            loadReceiver();
            super.visitVarInsn(Opcodes.ALOAD, argumentsLocal);
            super.visitInsn(Opcodes.ACONST_NULL);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, DISPATCHER, "exit",
                    Type.getMethodDescriptor(OBJECT, Type.getType(String.class), OBJECT,
                            Type.getType(Object[].class), OBJECT), false);
            super.visitInsn(Opcodes.POP);
        }

        private void emitExit() {
            super.visitVarInsn(returnType.getOpcode(Opcodes.ISTORE), returnLocal);
            pushString(key);
            loadReceiver();
            super.visitVarInsn(Opcodes.ALOAD, argumentsLocal);
            super.visitVarInsn(returnType.getOpcode(Opcodes.ILOAD), returnLocal);
            box(returnType);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, DISPATCHER, "exit",
                    Type.getMethodDescriptor(OBJECT, Type.getType(String.class), OBJECT,
                            Type.getType(Object[].class), OBJECT), false);
            unbox(returnType);
        }

        private void loadReceiver() {
            if (staticMethod) {
                super.visitInsn(Opcodes.ACONST_NULL);
            } else {
                super.visitVarInsn(Opcodes.ALOAD, 0);
            }
        }

        private void pushString(String value) {
            if (value == null) {
                super.visitInsn(Opcodes.ACONST_NULL);
            } else {
                super.visitLdcInsn(value);
            }
        }

        private void pushInt(int value) {
            if (value >= -1 && value <= 5) {
                super.visitInsn(Opcodes.ICONST_0 + value);
            } else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
                super.visitIntInsn(Opcodes.BIPUSH, value);
            } else if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) {
                super.visitIntInsn(Opcodes.SIPUSH, value);
            } else {
                super.visitLdcInsn(value);
            }
        }

        private void box(Type type) {
            switch (type.getSort()) {
                case Type.BOOLEAN -> invokeBox("java/lang/Boolean", "(Z)Ljava/lang/Boolean;");
                case Type.CHAR -> invokeBox("java/lang/Character", "(C)Ljava/lang/Character;");
                case Type.BYTE -> invokeBox("java/lang/Byte", "(B)Ljava/lang/Byte;");
                case Type.SHORT -> invokeBox("java/lang/Short", "(S)Ljava/lang/Short;");
                case Type.INT -> invokeBox("java/lang/Integer", "(I)Ljava/lang/Integer;");
                case Type.FLOAT -> invokeBox("java/lang/Float", "(F)Ljava/lang/Float;");
                case Type.LONG -> invokeBox("java/lang/Long", "(J)Ljava/lang/Long;");
                case Type.DOUBLE -> invokeBox("java/lang/Double", "(D)Ljava/lang/Double;");
                default -> {
                }
            }
        }

        private void invokeBox(String owner, String descriptor) {
            super.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "valueOf", descriptor, false);
        }

        private void unbox(Type type) {
            switch (type.getSort()) {
                case Type.BOOLEAN -> invokeUnbox("java/lang/Boolean", "booleanValue", "()Z");
                case Type.CHAR -> invokeUnbox("java/lang/Character", "charValue", "()C");
                case Type.BYTE -> invokeUnbox("java/lang/Byte", "byteValue", "()B");
                case Type.SHORT -> invokeUnbox("java/lang/Short", "shortValue", "()S");
                case Type.INT -> invokeUnbox("java/lang/Integer", "intValue", "()I");
                case Type.FLOAT -> invokeUnbox("java/lang/Float", "floatValue", "()F");
                case Type.LONG -> invokeUnbox("java/lang/Long", "longValue", "()J");
                case Type.DOUBLE -> invokeUnbox("java/lang/Double", "doubleValue", "()D");
                case Type.OBJECT -> {
                    if (!"java/lang/Object".equals(type.getInternalName())) {
                        super.visitTypeInsn(Opcodes.CHECKCAST, type.getInternalName());
                    }
                }
                case Type.ARRAY -> super.visitTypeInsn(Opcodes.CHECKCAST, type.getInternalName());
                default -> {
                }
            }
        }

        private void invokeUnbox(String owner, String name, String descriptor) {
            super.visitTypeInsn(Opcodes.CHECKCAST, owner);
            super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, name, descriptor, false);
        }
    }

    private static final class LoaderAwareClassWriter extends ClassWriter {

        private final ClassLoader loader;

        private LoaderAwareClassWriter(ClassReader reader, ClassLoader loader) {
            super(reader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
            this.loader = loader;
        }

        @Override
        protected String getCommonSuperClass(String type1, String type2) {
            try {
                Class<?> first = Class.forName(type1.replace('/', '.'), false, loader);
                Class<?> second = Class.forName(type2.replace('/', '.'), false, loader);
                if (first.isAssignableFrom(second)) {
                    return type1;
                }
                if (second.isAssignableFrom(first)) {
                    return type2;
                }
                if (first.isInterface() || second.isInterface()) {
                    return "java/lang/Object";
                }
                do {
                    first = first.getSuperclass();
                } while (first != null && !first.isAssignableFrom(second));
                return first == null ? "java/lang/Object" : first.getName().replace('.', '/');
            } catch (Throwable ignored) {
                return "java/lang/Object";
            }
        }
    }
}

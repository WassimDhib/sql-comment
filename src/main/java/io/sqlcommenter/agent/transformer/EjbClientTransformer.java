package io.sqlcommenter.agent.transformer;

import org.objectweb.asm.*;
import org.objectweb.asm.commons.AdviceAdapter;
import org.objectweb.asm.commons.Method;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.logging.Logger;

/**
 * Instrumente {@code jboss-ejb-client} pour chronométrer les appels d'EJB distants.
 *
 * <p>Deux méthodes sont touchées, le reste des classes est recopié tel quel :
 * <ul>
 *   <li>{@code EJBInvocationHandler.invoke(Object, ProxyMethodInfo, Object[])} : début et fin
 *       de l'appel, retour normal comme exception ;</li>
 *   <li>{@code EJBClientInvocationContext.sendRequestInitial()} : récupère le contexte, qui
 *       porte l'EJB, la méthode et l'URI du serveur cible.</li>
 * </ul>
 */
public final class EjbClientTransformer implements ClassFileTransformer {

    private static final Logger LOG = Logger.getLogger(EjbClientTransformer.class.getName());

    static final String HANDLER = "org/jboss/ejb/client/EJBInvocationHandler";
    static final String CONTEXT = "org/jboss/ejb/client/EJBClientInvocationContext";

    private static final String INVOKE_DESC =
            "(Ljava/lang/Object;Lorg/jboss/ejb/client/EJBProxyInformation$ProxyMethodInfo;"
            + "[Ljava/lang/Object;)Ljava/lang/Object;";

    private static final Type RUNTIME =
            Type.getObjectType("io/sqlcommenter/agent/transformer/EjbCallRuntime");
    private static final Type OBJECT = Type.getType(Object.class);

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> redefined,
                            ProtectionDomain pd, byte[] bytes) {
        if (!HANDLER.equals(className) && !CONTEXT.equals(className)) return null;
        try {
            return rewrite(className, bytes);
        } catch (Throwable t) {
            LOG.warning("[EjbTransformer] Échec : " + className + " — " + t);
            return null;
        }
    }

    public boolean shouldTransform(String dotClassName) {
        String name = dotClassName.replace('.', '/');
        return HANDLER.equals(name) || CONTEXT.equals(name);
    }

    private static byte[] rewrite(final String className, byte[] bytes) {
        ClassReader cr = new ClassReader(bytes);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_FRAMES) {
            @Override protected String getCommonSuperClass(String a, String b) {
                return "java/lang/Object";   // aucun chargement de classe
            }
        };
        final boolean[] found = new boolean[1];
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int acc, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(acc, name, desc, sig, ex);
                if (HANDLER.equals(className) && "invoke".equals(name) && INVOKE_DESC.equals(desc)) {
                    found[0] = true;
                    return new TimingVisitor(mv, acc, name, desc);
                }
                if (CONTEXT.equals(className) && "sendRequestInitial".equals(name) && "()V".equals(desc)) {
                    found[0] = true;
                    return new ContextVisitor(mv, acc, name, desc);
                }
                return mv;
            }
        }, ClassReader.EXPAND_FRAMES);

        if (!found[0]) {
            LOG.warning("[EjbTransformer] Méthode attendue absente de " + className
                    + " : version de jboss-ejb-client non supportée, appels EJB non mesurés.");
            return null;
        }
        LOG.info("[EjbTransformer] Instrumenté : " + className.replace('/', '.'));
        return cw.toByteArray();
    }

    /** Appelle le runtime en absorbant toute erreur de liaison (isolation JBoss Modules). */
    private abstract static class GuardedAdvice extends AdviceAdapter {
        GuardedAdvice(MethodVisitor mv, int acc, String name, String desc) {
            super(Opcodes.ASM9, mv, acc, name, desc);
        }

        void guarded(Runnable call) {
            Label start = new Label(), end = new Label(), failed = new Label(), after = new Label();
            mv.visitTryCatchBlock(start, end, failed, "java/lang/LinkageError");
            mv.visitLabel(start);
            call.run();
            mv.visitLabel(end);
            mv.visitJumpInsn(GOTO, after);
            mv.visitLabel(failed);
            mv.visitInsn(POP);
            mv.visitLabel(after);
        }
    }

    private static final class ContextVisitor extends GuardedAdvice {
        ContextVisitor(MethodVisitor mv, int acc, String name, String desc) { super(mv, acc, name, desc); }

        @Override protected void onMethodEnter() {
            guarded(new Runnable() { public void run() {
                loadThis();
                invokeStatic(RUNTIME, new Method("context", "(Ljava/lang/Object;)V"));
            }});
        }
    }

    /** Équivaut à un try/catch(Throwable)/rethrow autour du corps d'origine. */
    private static final class TimingVisitor extends GuardedAdvice {
        private final Label bodyStart = new Label();
        private int token;

        TimingVisitor(MethodVisitor mv, int acc, String name, String desc) { super(mv, acc, name, desc); }

        @Override protected void onMethodEnter() {
            token = newLocal(OBJECT);
            visitInsn(ACONST_NULL);
            storeLocal(token);
            guarded(new Runnable() { public void run() {
                invokeStatic(RUNTIME, new Method("enter", "()Ljava/lang/Object;"));
                storeLocal(token);
            }});
            mv.visitLabel(bodyStart);
        }

        @Override protected void onMethodExit(int opcode) {
            if (opcode == ATHROW) return;           // traité par le handler global
            final int result = newLocal(OBJECT);    // pile vidée : le catch de guarded() la perdrait
            storeLocal(result);
            exit(-1);
            loadLocal(result);
        }

        @Override public void visitMaxs(int maxStack, int maxLocals) {
            Label bodyEnd = new Label();
            mv.visitLabel(bodyEnd);
            // Déclaré en dernier : les try/catch d'origine restent prioritaires
            mv.visitTryCatchBlock(bodyStart, bodyEnd, bodyEnd, "java/lang/Throwable");
            int error = newLocal(Type.getType(Throwable.class));
            storeLocal(error);
            exit(error);
            loadLocal(error);
            mv.visitInsn(ATHROW);
            super.visitMaxs(maxStack, maxLocals);
        }

        private void exit(final int error) {
            guarded(new Runnable() { public void run() {
                loadLocal(token);
                if (error < 0) mv.visitInsn(ACONST_NULL); else loadLocal(error);
                invokeStatic(RUNTIME, new Method("exit", "(Ljava/lang/Object;Ljava/lang/Throwable;)V"));
            }});
        }
    }
}

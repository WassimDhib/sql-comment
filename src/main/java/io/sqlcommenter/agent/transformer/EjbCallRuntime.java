package io.sqlcommenter.agent.transformer;

/**
 * Pont statique appelé depuis le bytecode transformé de {@code jboss-ejb-client}.
 *
 * <p>Comme {@link SqlCommenterRuntime}, cette classe vit dans le bootstrap classloader et
 * son package est rendu visible de tous les modules JBoss. Elle ne dépend que du JDK.
 *
 * <p>Séquence pour un appel d'EJB :
 * <pre>
 *   EJBInvocationHandler.invoke()                      → token = enter()
 *     EJBClientInvocationContext.sendRequestInitial()  → context(ctx)
 *   retour ou exception de invoke()                    → exit(token, erreur)
 * </pre>
 * {@code equals/hashCode/toString} sur un proxy passent aussi par {@code invoke()} mais
 * n'envoient aucune requête : sans contexte, rien n'est enregistré.
 *
 * <p>Aucune méthode ne lève d'exception : la mesure ne doit jamais perturber l'appel métier.
 */
public final class EjbCallRuntime {

    /** Implémenté côté agent (classloader isolé). */
    public interface Recorder {
        /**
         * @param invocationContext instance de EJBClientInvocationContext
         * @param startMillis       heure de début (epoch, ms)
         * @param durationNanos     durée vue par l'appelant
         * @param error             exception reçue par l'appelant, ou {@code null}
         */
        void record(Object invocationContext, long startMillis, long durationNanos, Throwable error);
    }

    /** Un appel en cours. {@code parent} gère les appels imbriqués sur un même thread. */
    private static final class Call {
        final Call parent;
        final long startMillis = System.currentTimeMillis();
        final long startNanos  = System.nanoTime();
        Object context;

        Call(Call parent) { this.parent = parent; }
    }

    private static final ThreadLocal<Call> CURRENT = new ThreadLocal<Call>();

    private static volatile Recorder recorder;

    private EjbCallRuntime() {}

    public static void setRecorder(Recorder r) { recorder = r; }

    /** Entrée de EJBInvocationHandler.invoke(). Retourne {@code null} si la mesure est inactive. */
    public static Object enter() {
        try {
            if (recorder == null) return null;
            Call call = new Call(CURRENT.get());
            CURRENT.set(call);
            return call;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Entrée de EJBClientInvocationContext.sendRequestInitial(). */
    public static void context(Object invocationContext) {
        try {
            Call call = CURRENT.get();
            if (call != null && call.context == null) call.context = invocationContext;
        } catch (Throwable ignored) {}
    }

    /** Sortie de EJBInvocationHandler.invoke(), normale ({@code error == null}) ou non. */
    public static void exit(Object token, Throwable error) {
        if (token == null) return;
        try {
            long end = System.nanoTime();
            Call call = (Call) token;
            if (call.parent == null) CURRENT.remove(); else CURRENT.set(call.parent);
            Recorder r = recorder;
            if (r != null && call.context != null)
                r.record(call.context, call.startMillis, end - call.startNanos, error);
        } catch (Throwable ignored) {}
    }
}

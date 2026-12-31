package io.sqlcommenter.agent.ejb;

import io.sqlcommenter.agent.core.AgentConfig;
import io.sqlcommenter.agent.transformer.EjbCallRuntime;

import java.io.File;
import java.lang.reflect.Method;
import java.net.URI;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Future;
import java.util.logging.Logger;

/**
 * Met en forme chaque appel d'EJB externe et le confie à {@link RollingFileWriter}.
 *
 * <p>Le contexte d'invocation est lu par réflexion sur l'API publique de
 * {@code jboss-ejb-client} : l'agent n'a aucune dépendance de compilation vers JBoss.
 */
public final class EjbCallLogger implements EjbCallRuntime.Recorder {

    private static final Logger LOG = Logger.getLogger(EjbCallLogger.class.getName());

    public static final String KEY_ENABLED       = "ejb.timing";
    public static final String KEY_FILE          = "ejb.log.file";
    public static final String KEY_MIN_DURATION  = "ejb.log.min_duration_ms";
    public static final String KEY_INCLUDE_LOCAL = "ejb.log.include_local";
    public static final String KEY_MAX_SIZE_MB   = "ejb.log.max_size_mb";
    public static final String KEY_MAX_FILES     = "ejb.log.max_files";

    private static final String DEFAULT_FILE_NAME = "ejb-calls.log";

    private final RollingFileWriter writer;
    private final long minDurationNanos;
    private final boolean includeLocal;
    private volatile Accessors accessors;
    private volatile boolean warned;

    public EjbCallLogger(AgentConfig config) {
        this.minDurationNanos = getLong(config, KEY_MIN_DURATION, 0) * 1000000L;
        this.includeLocal     = config.getBoolean(KEY_INCLUDE_LOCAL, false);
        this.writer = new RollingFileWriter(resolveFile(config.get(KEY_FILE)),
                Math.max(1, getLong(config, KEY_MAX_SIZE_MB, 50)) * 1024 * 1024,
                (int) Math.max(1, getLong(config, KEY_MAX_FILES, 5)));
    }

    public File getFile() { return writer.getFile(); }

    /** Vide la file d'attente et ferme le fichier. */
    public void close() { writer.close(); }

    @Override
    public void record(Object ctx, long startMillis, long durationNanos, Throwable error) {
        if (durationNanos < minDurationNanos) return;
        try {
            Accessors a = accessors;
            if (a == null || a.type != ctx.getClass()) accessors = a = new Accessors(ctx.getClass());

            URI destination = (URI) a.destination.invoke(ctx);
            // Même JVM : WildFly route l'appel vers « local:- », ce n'est pas un appel externe
            if (!includeLocal && destination != null && "local".equals(destination.getScheme())) return;

            writer.write(format(a, ctx, destination, startMillis, durationNanos, error));
        } catch (Throwable t) {
            if (!warned) {
                warned = true;
                LOG.warning("[EjbCallLogger] Appel EJB non journalisé : " + t);
            }
        }
    }

    private static String format(Accessors a, Object ctx, URI destination, long startMillis,
                                 long durationNanos, Throwable error) throws Exception {
        Object locator = a.locator.invoke(ctx);
        Method method  = (Method) a.method.invoke(ctx);
        boolean async  = (Boolean) a.clientAsync.invoke(ctx)
                || Future.class.isAssignableFrom(method.getReturnType());

        StringBuilder sb = new StringBuilder(256);
        sb.append(new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX").format(new Date(startMillis)));
        sb.append(" duration_ms=").append(String.format(Locale.ROOT, "%.3f", durationNanos / 1e6));
        sb.append(" status=").append(error == null ? "OK" : "ERROR");
        sb.append(" mode=").append(async ? "async" : "sync");
        field(sb, "ejb", ejbName(a, locator));
        field(sb, "view", ((Class<?>) a.view.invoke(locator)).getName());
        field(sb, "method", signature(method));
        field(sb, "destination", destination == null ? "unknown" : destination.toString());
        field(sb, "thread", Thread.currentThread().getName());
        if (error != null) {
            field(sb, "error", error.getClass().getName());
            field(sb, "message", error.getMessage());
        }
        return sb.toString();
    }

    /** app/module/bean, ou app/module/distinct/bean. */
    private static String ejbName(Accessors a, Object locator) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Method m : new Method[]{a.app, a.module, a.distinct}) {
            Object part = m.invoke(locator);
            if (part != null && !part.toString().isEmpty()) sb.append(part).append('/');
        }
        return sb.append(a.bean.invoke(locator)).toString();
    }

    /** Types des paramètres seulement : les valeurs peuvent contenir des données sensibles. */
    private static String signature(Method method) {
        StringBuilder sb = new StringBuilder(method.getName()).append('(');
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(types[i].getSimpleName());
        }
        return sb.append(')').toString();
    }

    /** Ajoute {@code key="value"} sur une seule ligne, quel que soit le contenu. */
    private static void field(StringBuilder sb, String key, String value) {
        sb.append(' ').append(key).append("=\"");
        if (value != null) {
            int len = Math.min(value.length(), 500);
            for (int i = 0; i < len; i++) {
                char c = value.charAt(i);
                if (c == '"') sb.append('\'');
                else sb.append(Character.isISOControl(c) ? ' ' : c);
            }
        }
        sb.append('"');
    }

    private static File resolveFile(String configured) {
        if (configured != null && !configured.trim().isEmpty()) return new File(configured.trim());
        String dir = System.getProperty("jboss.server.log.dir");
        String tomcat = System.getProperty("catalina.base");
        if (dir == null && tomcat != null) dir = tomcat + File.separator + "logs";
        return new File(dir != null ? dir : ".", DEFAULT_FILE_NAME);
    }

    private static long getLong(AgentConfig config, String key, long def) {
        String raw = config.get(key);
        if (raw == null || raw.trim().isEmpty()) return def;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            LOG.warning("[EjbCallLogger] Valeur invalide " + key + "=" + raw + ", défaut : " + def);
            return def;
        }
    }

    /** Méthodes publiques de jboss-ejb-client, résolues une fois par classe de contexte. */
    private static final class Accessors {
        final Class<?> type;
        final Method destination, locator, method, clientAsync;
        final Method app, module, distinct, bean, view;

        Accessors(Class<?> type) throws Exception {
            this.type   = type;
            destination = type.getMethod("getDestination");
            locator     = type.getMethod("getLocator");
            method      = type.getMethod("getInvokedMethod");
            clientAsync = type.getMethod("isClientAsync");
            Class<?> loc = locator.getReturnType();     // EJBLocator, classe publique
            app      = loc.getMethod("getAppName");
            module   = loc.getMethod("getModuleName");
            distinct = loc.getMethod("getDistinctName");
            bean     = loc.getMethod("getBeanName");
            view     = loc.getMethod("getViewType");
        }
    }
}

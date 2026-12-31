package org.jboss.ejb.client;

import java.net.URI;
import java.util.concurrent.Callable;

/** {@code invoke} a la même signature que l'original. */
public class EJBInvocationHandler {
    private final URI destination;
    private final Callable<Object> body;

    public EJBInvocationHandler(String destination, Callable<Object> body) {
        this.destination = URI.create(destination); this.body = body;
    }

    Object invoke(Object proxy, EJBProxyInformation.ProxyMethodInfo info, Object... args) throws Exception {
        if (info == null) return "toString";            // méthode locale : aucune requête
        new EJBClientInvocationContext(info.method, destination).sendRequestInitial();
        try {
            return body.call();
        } catch (IllegalStateException e) {
            throw new RuntimeException("traduite", e);
        }
    }

    /** Point d'entrée public pour les tests. */
    public Object call(java.lang.reflect.Method m) throws Exception {
        return invoke(null, m == null ? null : new EJBProxyInformation.ProxyMethodInfo(m));
    }
}

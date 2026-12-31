package org.jboss.ejb.client;

/** Doublure minimale de jboss-ejb-client, pour tester l'instrumentation sans JBoss. */
public class EJBProxyInformation {
    public static class ProxyMethodInfo {
        final java.lang.reflect.Method method;
        public ProxyMethodInfo(java.lang.reflect.Method method) { this.method = method; }
    }
}

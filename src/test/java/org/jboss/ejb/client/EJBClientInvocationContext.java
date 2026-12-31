package org.jboss.ejb.client;

import java.lang.reflect.Method;
import java.net.URI;

public class EJBClientInvocationContext {
    private final Method method;
    private final URI destination;

    EJBClientInvocationContext(Method method, URI destination) {
        this.method = method; this.destination = destination;
    }

    void sendRequestInitial() {}

    public URI getDestination()       { return destination; }
    public EJBLocator getLocator()    { return new EJBLocator(); }
    public Method getInvokedMethod()  { return method; }
    public boolean isClientAsync()    { return false; }
}

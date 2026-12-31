package org.jboss.ejb.client;

public class EJBLocator {
    public String getAppName()      { return "app"; }
    public String getModuleName()   { return "module"; }
    public String getDistinctName() { return ""; }
    public String getBeanName()     { return "OrderBean"; }
    public Class<?> getViewType()   { return Runnable.class; }
}

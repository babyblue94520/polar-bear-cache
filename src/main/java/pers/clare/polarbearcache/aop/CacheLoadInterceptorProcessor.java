package pers.clare.polarbearcache.aop;

import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.cache.interceptor.CacheAspectSupport;
import org.springframework.cache.interceptor.CacheInterceptor;
import org.springframework.core.Ordered;
import org.springframework.core.PriorityOrdered;

/**
 * Replaces Spring's cache interceptor with {@link CacheLoadInterceptor}, keeping its settings.
 * It must run before auto-proxying starts, which creates the interceptor early.
 */
public class CacheLoadInterceptorProcessor implements
        BeanPostProcessor, PriorityOrdered, BeanFactoryAware, SmartInitializingSingleton {
    private BeanFactory beanFactory;

    @Override
    public void setBeanFactory(BeanFactory beanFactory) {
        this.beanFactory = beanFactory;
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean.getClass() != CacheInterceptor.class) return bean;
        CacheInterceptor source = (CacheInterceptor) bean;
        CacheLoadInterceptor interceptor = new CacheLoadInterceptor();
        // Suppliers keep user configuration lazy; the cache manager is resolved after startup.
        interceptor.configure(source::getErrorHandler, source::getKeyGenerator, source::getCacheResolver, () -> null);
        interceptor.setCacheOperationSource(source.getCacheOperationSource());
        interceptor.setBeanFactory(beanFactory);
        return interceptor;
    }

    /**
     * With any other interceptor, or the aspect used in AspectJ mode, {@code @CachePut} would store its value without notifying other instances,
     * and {@code @Cacheable} could keep outdated values. Fail at startup rather than serve old data later.
     */
    @Override
    public void afterSingletonsInstantiated() {
        ((ListableBeanFactory) beanFactory).getBeansOfType(CacheAspectSupport.class, false, false).forEach((name, bean) -> {
            if (bean instanceof CacheLoadInterceptor) return;
            throw new IllegalStateException("Cache interceptor '" + name + "' (" + bean.getClass().getName()
                    + ") must extend " + CacheLoadInterceptor.class.getName()
                    + " and must not be created before bean post-processors are registered."
                    + " AspectJ mode is not supported.");
        });
    }
}

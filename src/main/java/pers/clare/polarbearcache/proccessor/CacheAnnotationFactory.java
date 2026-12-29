package pers.clare.polarbearcache.proccessor;

import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.cache.annotation.AnnotationCacheOperationSource;
import org.springframework.cache.interceptor.CacheOperation;
import org.springframework.cache.interceptor.CacheableOperation;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.util.StringUtils;
import pers.clare.polarbearcache.annotation.CacheAlive;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

public class CacheAnnotationFactory implements BeanPostProcessor {
    private final AnnotationCacheOperationSource operationSource = new AnnotationCacheOperationSource();
    private final Map<String, CacheAliveConfig> cacheAliveMap = new ConcurrentHashMap<>();
    private final List<Consumer<String>> cacheAliveListeners = new CopyOnWriteArrayList<>();

    public CacheAliveConfig getCacheAlive(String name) {
        return cacheAliveMap.get(name);
    }

    /**
     * Registers a listener for cache names whose settings become available, after {@link #getCacheAlive} returns them.
     */
    public void onCacheAlive(Consumer<String> listener) {
        cacheAliveListeners.add(listener);
    }

    @Override
    public Object postProcessBeforeInitialization(Object bean, String beanName) {
        Class<?> targetClass = AopUtils.getTargetClass(bean);
        CacheAlive classAlive = AnnotatedElementUtils.findMergedAnnotation(targetClass, CacheAlive.class);
        Set<String> configured = new HashSet<>();
        for (Method method : targetClass.getMethods()) {
            Collection<CacheOperation> operations = operationSource.getCacheOperations(method, targetClass);
            if (operations == null) continue;
            CacheAlive alive = AnnotatedElementUtils.findMergedAnnotation(method, CacheAlive.class);
            if (alive == null) alive = classAlive;
            if (alive == null) continue;
            long ttl = StringUtils.hasLength(alive.value())
                    ? DurationStyle.detectAndParse(alive.value()).toMillis() : 0;
            CacheAliveConfig config = new CacheAliveConfig(ttl, alive.extension());
            for (CacheOperation operation : operations) {
                if (operation instanceof CacheableOperation) {
                    for (String name : operation.getCacheNames()) {
                        cacheAliveMap.put(name, config);
                        configured.add(name);
                    }
                }
            }
        }
        for (String name : configured) {
            for (Consumer<String> listener : cacheAliveListeners) listener.accept(name);
        }
        return bean;
    }
}

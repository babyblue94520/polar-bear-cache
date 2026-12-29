package pers.clare.polarbearcache.aop;

import org.springframework.cache.Cache;
import org.springframework.cache.interceptor.*;
import pers.clare.polarbearcache.impl.CacheInvocationView;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * Gives {@code @Cacheable} and {@code @CachePut} operations a cache view per invocation:
 * loads are linked to their later put, and writes invalidate instead of storing.
 * A custom cache interceptor must extend this class.
 */
public class CacheLoadInterceptor extends CacheInterceptor {

    @Override
    protected CacheOperationContext getOperationContext(
            CacheOperation operation, Method method, Object[] args, Object target, Class<?> targetClass
    ) {
        UnaryOperator<Cache> view;
        if (operation instanceof CachePutOperation) {
            view = CacheInvocationView::forWrite;
        } else if (operation instanceof CacheableOperation && !((CacheableOperation) operation).isSync()) {
            view = CacheInvocationView::forLoad;
        } else {
            // A synchronized load is checked inside the cache.
            return super.getOperationContext(operation, method, args, target, targetClass);
        }
        return new ViewContext(getCacheOperationMetadata(operation, method, targetClass), args, target, view);
    }

    private final class ViewContext extends CacheOperationContext {
        private final List<Cache> views = new ArrayList<>(1);

        private ViewContext(
                CacheOperationMetadata metadata, Object[] args, Object target, UnaryOperator<Cache> view
        ) {
            super(metadata, args, target);
            for (Cache cache : super.getCaches()) views.add(view.apply(cache));
        }

        @Override
        protected Collection<? extends Cache> getCaches() {
            return views;
        }
    }
}

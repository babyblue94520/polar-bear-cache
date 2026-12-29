package pers.clare.polarbearcache;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigureBefore;
import org.springframework.boot.autoconfigure.cache.CacheAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import pers.clare.polarbearcache.impl.BasicCacheManager;
import pers.clare.polarbearcache.impl.CacheDependenciesImpl;
import pers.clare.polarbearcache.proccessor.CacheAnnotationFactory;

@ConditionalOnBean(PolarBearCacheConfiguration.class)
@AutoConfigureBefore(CacheAutoConfiguration.class)
public class PolarBearCacheAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(PolarBearCacheDependencies.class)
    public PolarBearCacheDependencies cacheDependencies() {
        return new CacheDependenciesImpl();
    }

    @Bean
    @Primary
    @ConditionalOnMissingBean(PolarBearCacheManager.class)
    public PolarBearCacheManager cacheManager(
            CacheAnnotationFactory cacheAnnotationFactory
            , PolarBearCacheProperties properties
            , PolarBearCacheDependencies cacheDependencies
            , ObjectProvider<PolarBearCacheEventService> eventService
    ) {
        return new BasicCacheManager(
                cacheAnnotationFactory
                , properties
                , cacheDependencies
                , eventService.getIfAvailable()
        );
    }

}

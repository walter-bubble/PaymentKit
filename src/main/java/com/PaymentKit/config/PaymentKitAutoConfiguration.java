package com.PaymentKit.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

import java.time.Duration;

@AutoConfiguration
@EnableCaching
@EnableConfigurationProperties(PaymentKitProperties.class)
@ComponentScan(basePackages = "com.PaymentKit")
@EntityScan(basePackages = "com.PaymentKit.config.persistence")
@EnableJpaRepositories(basePackages = "com.PaymentKit.config.persistence")
public class PaymentKitAutoConfiguration {

    /**
     Configures an in-memory Caffeine cache that automatically expires M-Pesa
     and PayPal OAuth tokens after 50 minutes (safely before their 60-minute TTL).
     */
    @Bean
    public CacheManager paymentKitCacheManager() {
        CaffeineCacheManager cacheManager = new CaffeineCacheManager("mpesaAccessToken", "paypalAccessToken");
        cacheManager.setCaffeine(Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofMinutes(50))
                .maximumSize(10));
        return cacheManager;
    }
}

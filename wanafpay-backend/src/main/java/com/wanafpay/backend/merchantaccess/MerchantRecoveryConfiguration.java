package com.wanafpay.backend.merchantaccess;

import java.util.concurrent.Executor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration(proxyBeanMethods = false)
class MerchantRecoveryConfiguration {
    @Bean(defaultCandidate = false)
    Executor merchantRecoveryExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(48);
        executor.setThreadNamePrefix("merchant-recovery-");
        return executor;
    }
}

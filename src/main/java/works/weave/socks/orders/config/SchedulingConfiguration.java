package works.weave.socks.orders.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Runs the background jobs (shipment dispatch, refunds, stock release retries) on their own threads. Spring's
 * default is a single thread, on which one job waiting on a slow service holds up the others.
 */
@Configuration
public class SchedulingConfiguration {

    @Bean
    public ThreadPoolTaskScheduler taskScheduler(@Value("${orders.job-threads:3}") int threads) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(Math.max(1, threads));
        scheduler.setThreadNamePrefix("orders-job-");
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        return scheduler;
    }
}

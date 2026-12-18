package com.systemdesign.ratelimiter.ratelimit;

import org.springframework.context.annotation.Conditional;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Enables a limiter only when both selecting properties match: {@code ratelimiter.store}
 * (memory | redis, default memory) and {@code ratelimiter.algorithm}. Spring's
 * {@code @ConditionalOnProperty} cannot express this, because it needs a different expected value
 * for each of two properties.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
@Conditional(OnLimiterCondition.class)
public @interface ConditionalOnLimiter {
    String store();

    String algorithm();
}

package com.systemdesign.ratelimiter.ratelimit;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.util.Map;

class OnLimiterCondition implements Condition {

    static final String STORE_PROPERTY = "ratelimiter.store";
    static final String ALGORITHM_PROPERTY = "ratelimiter.algorithm";
    static final String DEFAULT_STORE = "memory";

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Map<String, Object> attributes = metadata.getAnnotationAttributes(ConditionalOnLimiter.class.getName());
        String store = context.getEnvironment().getProperty(STORE_PROPERTY, DEFAULT_STORE);
        String algorithm = context.getEnvironment().getProperty(ALGORITHM_PROPERTY);   // missing never matches
        return attributes.get("store").equals(store) && attributes.get("algorithm").equals(algorithm);
    }
}

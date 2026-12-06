package io.github.changhwandev.lockset;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.context.expression.MethodBasedEvaluationContext;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.util.ObjectUtils;
import org.springframework.util.StringUtils;

/** Turns the SpEL expressions of a @LockSet into the actual lock keys. */
public class LockSetKeyResolver {

    private final ExpressionParser parser = new SpelExpressionParser();

    private final ParameterNameDiscoverer parameterNames = new DefaultParameterNameDiscoverer();

    private final Map<String, Expression> expressions = new ConcurrentHashMap<>();

    private final String keyPrefix;

    public LockSetKeyResolver(String keyPrefix) {
        this.keyPrefix = keyPrefix;
    }

    public List<String> resolve(LockSet lockSet, Method method, Object[] arguments, Object target) {
        MethodBasedEvaluationContext context =
                new MethodBasedEvaluationContext(target, method, arguments, this.parameterNames);
        String base = StringUtils.hasText(lockSet.namespace())
                ? this.keyPrefix + ":" + lockSet.namespace() + ":"
                : this.keyPrefix + ":";
        List<String> keys = new ArrayList<>();
        for (String expression : lockSet.keys()) {
            Object value = this.expressions.computeIfAbsent(expression, this.parser::parseExpression)
                    .getValue(context);
            collect(expression, value, base, keys);
        }
        return keys;
    }

    private void collect(String expression, Object value, String base, List<String> keys) {
        if (value instanceof Iterable<?> iterable) {
            for (Object element : iterable) {
                keys.add(base + requireKey(expression, element));
            }
        }
        else if (value != null && value.getClass().isArray()) {
            for (Object element : ObjectUtils.toObjectArray(value)) {
                keys.add(base + requireKey(expression, element));
            }
        }
        else {
            keys.add(base + requireKey(expression, value));
        }
    }

    /** An empty key would make unrelated callers contend for the same lock, so it is rejected. */
    private String requireKey(String expression, Object value) {
        String key = (value != null ? value.toString() : null);
        if (!StringUtils.hasText(key)) {
            throw new IllegalArgumentException("Lock key is empty. Expression: " + expression);
        }
        return key;
    }
}

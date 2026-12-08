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

/**
 * Turns the SpEL expressions of a @LockSet, or the values given to LockSetTemplate, into the
 * actual lock keys. Both go through the same rules, so the annotation and the template lock the
 * same key for the same namespace and value.
 */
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
        String base = base(lockSet.namespace());
        List<String> keys = new ArrayList<>();
        for (String expression : lockSet.keys()) {
            Object value = this.expressions.computeIfAbsent(expression, this.parser::parseExpression)
                    .getValue(context);
            collect("expression " + expression, value, base, keys);
        }
        return keys;
    }

    /**
     * Builds the keys from values given in code. Each value is one key, or a Collection or array
     * of keys, as with the result of a SpEL expression.
     *
     * @param namespace placed before each key; empty or null for none
     */
    public List<String> resolve(String namespace, Object[] values) {
        String base = base(namespace);
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < values.length; i++) {
            collect("key argument " + (i + 1), values[i], base, keys);
        }
        return keys;
    }

    private String base(String namespace) {
        return StringUtils.hasText(namespace)
                ? this.keyPrefix + ":" + namespace + ":"
                : this.keyPrefix + ":";
    }

    private void collect(String source, Object value, String base, List<String> keys) {
        if (value instanceof Iterable<?> iterable) {
            for (Object element : iterable) {
                keys.add(base + requireKey(source, element));
            }
        }
        else if (value != null && value.getClass().isArray()) {
            for (Object element : ObjectUtils.toObjectArray(value)) {
                keys.add(base + requireKey(source, element));
            }
        }
        else {
            keys.add(base + requireKey(source, value));
        }
    }

    /** An empty key would make unrelated callers contend for the same lock, so it is rejected. */
    private String requireKey(String source, Object value) {
        String key = (value != null ? value.toString() : null);
        if (!StringUtils.hasText(key)) {
            throw new IllegalArgumentException("Lock key is empty. Comes from " + source);
        }
        return key;
    }
}

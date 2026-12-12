package io.github.changhwandev.lockset;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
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

    /** Whether a class keeps Object.toString(). Looked up once per class. */
    private static final ClassValue<Boolean> USES_OBJECT_TO_STRING = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("toString").getDeclaringClass() == Object.class;
            }
            catch (NoSuchMethodException ex) {
                return false;
            }
        }
    };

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
        for (Object element : elements(source, value)) {
            keys.add(base + requireKey(source, element));
        }
    }

    /**
     * A Collection or an array stands for its elements. Any other value is one key by itself.
     *
     * An Iterable that is not a Collection is rejected, because it does not say which of the two it
     * is. A java.nio.file.Path iterates over the names in it, so taking its elements would lock
     * "data" and "a.txt" for data/a.txt. Taking toString() instead would turn a lazy view over
     * several ids into the single key "[1, 2, 3]", which does not exclude a caller for one of them.
     */
    private static Collection<?> elements(String source, Object value) {
        if (value instanceof Collection<?> collection) {
            return collection;
        }
        if (value != null && value.getClass().isArray()) {
            return Arrays.asList(ObjectUtils.toObjectArray(value));
        }
        if (value instanceof Iterable<?>) {
            throw new IllegalArgumentException("Lock key is an Iterable that is not a Collection: "
                    + value.getClass().getName() + ". It could stand for one key or for a key per element. "
                    + "Comes from " + source
                    + ". Pass a Collection or an array to lock each element, or a String to lock one key");
        }
        return Collections.singletonList(value);
    }

    /**
     * An empty key would make unrelated callers contend for the same lock, so it is rejected. So is
     * a value whose class keeps Object.toString(), such as an entity passed in place of its id: its
     * key would differ for every instance, and two callers for the same thing would not exclude
     * each other.
     */
    private String requireKey(String source, Object value) {
        if (value != null && USES_OBJECT_TO_STRING.get(value.getClass())) {
            throw new IllegalArgumentException("Lock key comes from Object.toString() of "
                    + value.getClass().getName() + ", which differs for each instance. Comes from " + source
                    + ". Pass a value that names what to lock, such as an id");
        }
        String key = (value != null ? value.toString() : null);
        if (!StringUtils.hasText(key)) {
            throw new IllegalArgumentException("Lock key is empty. Comes from " + source);
        }
        return key;
    }
}

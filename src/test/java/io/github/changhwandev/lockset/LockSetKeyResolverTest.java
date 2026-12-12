package io.github.changhwandev.lockset;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Checks how the SpEL expressions of a @LockSet become lock keys. The keys are returned in the
 * order they were found; sorting them is the job of LockSetExecutor.
 */
class LockSetKeyResolverTest {

    private final LockSetKeyResolver resolver = new LockSetKeyResolver("lockset");

    @Test
    void takesOneKeyForEachElementOfACollection() {
        assertThat(resolve(this.resolver, "shipAll", List.of("B-2", "A-1")))
                .containsExactly("lockset:stock:B-2", "lockset:stock:A-1");
    }

    @Test
    void takesOneKeyForEachElementOfAnArray() {
        assertThat(resolve(this.resolver, "shipArray", (Object) new String[] {"B-2", "A-1"}))
                .containsExactly("lockset:stock:B-2", "lockset:stock:A-1");
    }

    @Test
    void takesOneKeyForEachElementOfAPrimitiveArray() {
        assertThat(resolve(this.resolver, "shipIds", (Object) new long[] {7L, 3L}))
                .containsExactly("lockset:stock:7", "lockset:stock:3");
    }

    @Test
    void usesASingleValueAsOneKey() {
        assertThat(resolve(this.resolver, "shipOne", "A-1")).containsExactly("lockset:stock:A-1");
    }

    @Test
    void combinesTheKeysOfSeveralExpressions() {
        Order order = new Order("O-9", List.of("B-2", "A-1"));

        assertThat(resolve(this.resolver, "allocate", order))
                .containsExactly("lockset:stock:O-9", "lockset:stock:B-2", "lockset:stock:A-1");
    }

    @Test
    void leavesTheNamespaceOutWhenTheAnnotationHasNone() {
        assertThat(resolve(this.resolver, "shipWithoutNamespace", "A-1")).containsExactly("lockset:A-1");
    }

    @Test
    void putsTheGivenPrefixBeforeEveryKey() {
        assertThat(resolve(new LockSetKeyResolver("warehouse"), "shipOne", "A-1"))
                .containsExactly("warehouse:stock:A-1");
    }

    @Test
    void rejectsAKeyThatIsNull() {
        assertThatThrownBy(() -> resolve(this.resolver, "shipOne", (Object) null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("#barcode");
    }

    @Test
    void rejectsAKeyThatIsBlank() {
        assertThatThrownBy(() -> resolve(this.resolver, "shipOne", "  "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("#barcode");
    }

    @Test
    void rejectsACollectionThatHasANullElement() {
        assertThatThrownBy(() -> resolve(this.resolver, "shipAll", Arrays.asList("A-1", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("#barcodes");
    }

    @Test
    void rejectsAValueThatKeepsObjectToString() {
        assertThatThrownBy(() -> resolve(this.resolver, "allocateEntity", new Entity("O-9")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Object.toString()")
                .hasMessageContaining(Entity.class.getName())
                .hasMessageContaining("#entity")
                .hasMessageContaining("id");
    }

    @Test
    void rejectsACollectionElementThatKeepsObjectToString() {
        assertThatThrownBy(() -> resolve(this.resolver, "allocateEntities", List.of(new Entity("O-9"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Object.toString()")
                .hasMessageContaining("#entities");
    }

    @Test
    void rejectsAnArrayElementThatKeepsObjectToString() {
        assertThatThrownBy(() -> resolve(this.resolver, "allocateEntityArray",
                (Object) new Entity[] {new Entity("O-9")}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Object.toString()")
                .hasMessageContaining("#entities");
    }

    @Test
    void rejectsAnArrayNestedInACollection() {
        assertThatThrownBy(() -> resolve(this.resolver, "shipAnything", List.of(new long[] {7L})))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Object.toString()");
    }

    @Test
    void rejectsAnIterableThatIsNotACollection() {
        // A Path iterates over the names in it. Taken as elements, data/a.txt would lock "data"
        // and "a.txt" instead of the file.
        assertThatThrownBy(() -> resolve(this.resolver, "shipValue", Path.of("data", "a.txt")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Iterable")
                .hasMessageContaining("#value");
    }

    @Test
    void takesAnIterableInsideACollectionAsOneKey() {
        assertThat(resolve(this.resolver, "shipAnything", List.of(Path.of("a.txt"))))
                .containsExactly("lockset:stock:a.txt");
    }

    @Test
    void acceptsRecordsEnumsAndNumbers() {
        assertThat(resolve(this.resolver, "shipAnything", List.of(new Barcode("A-1"), Zone.NORTH, 7L, 'x')))
                .containsExactly("lockset:stock:Barcode[value=A-1]", "lockset:stock:NORTH", "lockset:stock:7",
                        "lockset:stock:x");
    }

    @Test
    void acceptsAClassThatInheritsAToStringOtherThanObjects() {
        assertThat(resolve(this.resolver, "shipAnything", List.of(new SpecialBarcode("A-1"))))
                .containsExactly("lockset:stock:A-1");
    }

    private static List<String> resolve(LockSetKeyResolver resolver, String methodName, Object... arguments) {
        Method method = Arrays.stream(Shipping.class.getDeclaredMethods())
                .filter(candidate -> candidate.getName().equals(methodName))
                .findFirst().orElseThrow();
        return resolver.resolve(method.getAnnotation(LockSet.class), method, arguments, new Shipping());
    }

    /** The methods are never invoked. Only their annotations and parameter names are read. */
    static class Shipping {

        @LockSet(keys = "#barcodes", namespace = "stock")
        void shipAll(List<String> barcodes) {
        }

        @LockSet(keys = "#barcodes", namespace = "stock")
        void shipArray(String[] barcodes) {
        }

        @LockSet(keys = "#ids", namespace = "stock")
        void shipIds(long[] ids) {
        }

        @LockSet(keys = "#barcode", namespace = "stock")
        void shipOne(String barcode) {
        }

        @LockSet(keys = {"#order.id", "#order.barcodes"}, namespace = "stock")
        void allocate(Order order) {
        }

        @LockSet(keys = "#barcode")
        void shipWithoutNamespace(String barcode) {
        }

        @LockSet(keys = "#entity", namespace = "stock")
        void allocateEntity(Entity entity) {
        }

        @LockSet(keys = "#entities", namespace = "stock")
        void allocateEntities(List<Entity> entities) {
        }

        @LockSet(keys = "#entities", namespace = "stock")
        void allocateEntityArray(Entity[] entities) {
        }

        @LockSet(keys = "#values", namespace = "stock")
        void shipAnything(List<Object> values) {
        }

        @LockSet(keys = "#value", namespace = "stock")
        void shipValue(Object value) {
        }
    }

    public record Order(String id, List<String> barcodes) {
    }

    /** Like a JPA entity without toString: its key would be Entity@1b6d3586. */
    static class Entity {

        final String id;

        Entity(String id) {
            this.id = id;
        }
    }

    public record Barcode(String value) {
    }

    enum Zone {
        NORTH
    }

    static class PlainBarcode {

        private final String value;

        PlainBarcode(String value) {
            this.value = value;
        }

        @Override
        public String toString() {
            return this.value;
        }
    }

    static class SpecialBarcode extends PlainBarcode {

        SpecialBarcode(String value) {
            super(value);
        }
    }
}

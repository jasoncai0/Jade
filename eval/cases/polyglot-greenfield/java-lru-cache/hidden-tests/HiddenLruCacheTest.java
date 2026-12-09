public class HiddenLruCacheTest {
    public static void main(String[] args) {
        boolean rejectedZero = false;
        try {
            new LruCache<String, Integer>(0);
        } catch (IllegalArgumentException expected) {
            rejectedZero = true;
        }
        assert rejectedZero : "Expected IllegalArgumentException for capacity 0";

        LruCache<String, Integer> cache = new LruCache<>(2);
        cache.put("a", 1);
        cache.put("b", 2);
        assert cache.get("a") == 1;
        cache.put("c", 3); // evicts "b"
        assert cache.get("b") == null : "Expected b to be evicted";
        assert cache.get("a") == 1;
        assert cache.get("c") == 3;
        cache.put("a", 10);
        assert cache.size() == 2;
        assert cache.get("a") == 10;
        System.out.println("HIDDEN_LRU_OK");
    }
}

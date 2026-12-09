import java.util.List;

public class PageSlice {
    public record Page<T>(List<T> items, boolean hasNext) {}

    public static <T> Page<T> slice(List<T> all, int offset, int limit) {
        if (offset < 0 || limit <= 0) {
            throw new IllegalArgumentException("Invalid offset or limit");
        }
        // BUG 1: crashes when offset >= all.size()
        // BUG 2: uses >= instead of > when computing hasNext
        int end = Math.min(all.size(), offset + limit);
        boolean hasNext = all.size() >= (offset + limit);
        return new Page<>(List.copyOf(all.subList(offset, end)), hasNext);
    }
}

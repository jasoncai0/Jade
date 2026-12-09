import java.util.List;

public class HiddenPageSliceTest {
    public static void main(String[] args) {
        PageSlice.Page<Integer> exactEnd = PageSlice.slice(List.of(1, 2, 3, 4), 2, 2);
        assert exactEnd.items().equals(List.of(3, 4));
        assert !exactEnd.hasNext() : "Exact end boundary must have hasNext=false";

        PageSlice.Page<Integer> pastEnd = PageSlice.slice(List.of(1, 2), 5, 2);
        assert pastEnd.items().isEmpty();
        assert !pastEnd.hasNext();
        System.out.println("HIDDEN_PAGINATOR_OK");
    }
}

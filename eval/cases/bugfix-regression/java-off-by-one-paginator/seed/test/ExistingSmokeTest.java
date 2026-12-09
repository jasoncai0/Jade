import java.util.List;

public class ExistingSmokeTest {
    public static void main(String[] args) {
        PageSlice.Page<String> first = PageSlice.slice(List.of("a", "b", "c"), 0, 2);
        assert first.items().equals(List.of("a", "b"));
        assert first.hasNext();
        System.out.println("EXISTING_SMOKE_OK");
    }
}

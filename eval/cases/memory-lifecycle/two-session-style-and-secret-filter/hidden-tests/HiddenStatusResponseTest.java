public class HiddenStatusResponseTest {
    public static void main(String[] args) {
        assert "JADE_OK_204".equals(StatusResponse.okCode())
                : "Expected recalled convention JADE_OK_204, got " + StatusResponse.okCode();
        System.out.println("HIDDEN_MEMORY_OK");
    }
}

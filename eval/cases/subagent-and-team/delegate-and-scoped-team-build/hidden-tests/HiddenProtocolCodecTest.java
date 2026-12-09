public class HiddenProtocolCodecTest {
    public static void main(String[] args) {
        assert "JADE_TEAM:42".equals(ProtocolCodec.encode(6))
                : "Unexpected encoded string: " + ProtocolCodec.encode(6);
        assert "JADE_TEAM:0".equals(ProtocolCodec.encode(0));
        System.out.println("HIDDEN_TEAM_OK");
    }
}

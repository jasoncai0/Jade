import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public class HiddenCsvTest {
    public static void main(String[] args) throws Exception {
        Path csv = Files.createTempFile("jade-csv-", ".csv");
        Files.writeString(csv, String.join("\n",
                "# monthly ledger",
                "category,amount",
                "",
                "compute,12.5",
                "storage,3.25",
                "compute,7.50",
                "# comment mid-file",
                "network,-1.25",
                "storage,6.75"
        ));
        PrintStream orig = System.out;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
            CsvStats.main(new String[]{csv.toString()});
        } finally {
            System.setOut(orig);
            Files.deleteIfExists(csv);
        }
        String out = buf.toString(StandardCharsets.UTF_8).trim().replace("\r\n", "\n");
        String expected = "compute:2:20.00\nnetwork:1:-1.25\nstorage:2:10.00";
        assert expected.equals(out) : "Unexpected output:\n" + out;
        System.out.println("HIDDEN_CSV_OK");
    }
}

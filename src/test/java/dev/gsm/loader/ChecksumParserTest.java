package dev.gsm.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class ChecksumParserTest {
    private static final String SHA_A = "c729b388668489ef0e3d65c2f34ff17eb9d724ef69bae56830a0fac587e960e2";
    private static final String SHA_B = "286a9b2ed9dabc833b8c9376f691dbe89769092df8961e41b15355186a0730f3";

    @Test
    void parsesStandardSha256SumsFormat() throws IOException {
        String body = ""
            + SHA_A.toUpperCase() + "  gsm-26.2-0.1.11.jar\n"
            + SHA_A + " *gsm-26.2.jar\n"
            + "\n"
            + SHA_B + "  gsm-26.3-0.1.11.jar\r\n";

        Map<String, String> parsed = ChecksumParser.parse(body);

        assertEquals(3, parsed.size());
        assertEquals(SHA_A, parsed.get("gsm-26.2-0.1.11.jar"));
        assertEquals(SHA_A, parsed.get("gsm-26.2.jar"));
        assertEquals(SHA_B, parsed.get("gsm-26.3-0.1.11.jar"));
    }

    @Test
    void rejectsPathTraversalFilenames() {
        assertThrows(IOException.class, () -> ChecksumParser.parse(SHA_A + "  ../gsm-26.2.jar\n"));
        assertThrows(IOException.class, () -> ChecksumParser.parse(SHA_A + "  sub/gsm-26.2.jar\n"));
        assertThrows(IOException.class, () -> ChecksumParser.parse(SHA_A + "  sub\\gsm-26.2.jar\n"));
    }

    @Test
    void rejectsConflictingDuplicateEntries() {
        String body = SHA_A + "  gsm-26.2-0.1.11.jar\n" + SHA_B + "  gsm-26.2-0.1.11.jar\n";
        assertThrows(IOException.class, () -> ChecksumParser.parse(body));
    }

    @Test
    void allowsIdenticalDuplicateEntries() throws IOException {
        String body = SHA_A + "  gsm-26.2-0.1.11.jar\n" + SHA_A + "  gsm-26.2-0.1.11.jar\n";
        Map<String, String> parsed = ChecksumParser.parse(body);
        assertEquals(Map.of("gsm-26.2-0.1.11.jar", SHA_A), parsed);
        assertTrue(ChecksumParser.isSafeFileName("gsm-26.2-0.1.11.jar"));
    }
}

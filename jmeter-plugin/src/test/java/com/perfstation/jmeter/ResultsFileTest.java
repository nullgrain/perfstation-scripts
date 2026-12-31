package com.perfstation.jmeter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.jmeter.samplers.SampleResult;
import org.junit.jupiter.api.Test;

class ResultsFileTest {

    @Test
    void writesTheCsvFormatOfJMeter() throws Exception {
        Sample sample = new Sample();
        sample.timestamp = 1_770_001_445_123L;
        sample.elapsed = 77;
        sample.label = "GET \"cart\", all";
        sample.success = true;
        sample.allThreads = 3;
        sample.responseMessage = "first\nsecond";
        sample.sutHostname = "shop.example.com";
        sample.bytes = 512L;
        ResultsFile file = new ResultsFile();
        try {
            file.write(sample);
            file.close();
            file.write(sample);

            assertEquals(1, file.samples());
            assertEquals("timeStamp,elapsed,label,responseCode,responseMessage,threadName,dataType,success,"
                    + "failureMessage,bytes,sentBytes,grpThreads,allThreads,URL,Latency,IdleTime,Connect,Hostname\n"
                    + "1770001445123,77,\"GET \"\"cart\"\", all\",,\"first\nsecond\",,,true,,"
                    + "512,,,3,http://shop.example.com,,,,\n",
                    new String(Files.readAllBytes(file.path), StandardCharsets.UTF_8));
        } finally {
            Files.deleteIfExists(file.path);
        }
    }

    @Test
    void explainsAWrongDirectoryForTemporaryFiles() {
        String directory = System.getProperty("java.io.tmpdir");
        try {
            for (String wrong : new String[] {"/no/such/directory", "not a path \0"}) {
                System.setProperty("java.io.tmpdir", wrong);
                String message = assertThrows(IOException.class, ResultsFile::new).getMessage();
                assertEquals("The plugin cannot create a file in the directory for temporary files " + wrong + ". Make "
                        + "sure that the directory exists, that it has free space, and that JMeter can write to it.", message);
            }
        } finally {
            System.setProperty("java.io.tmpdir", directory);
        }
    }

    /** With these values, PerfStation finds the requests of the transaction, and does not count them two times. */
    @Test
    void writesTheIdleTimeOfATransaction() throws Exception {
        SampleResult transaction = new SampleResult(1_770_001_445_123L, 80);
        transaction.setSampleLabel("Checkout");
        transaction.setResponseMessage("Number of samples in transaction : 2, number of failing samples : 0");
        transaction.setThreadName("Users 1-1");
        transaction.setIdleTime(3_000);
        SampleResult request = new SampleResult(1_770_001_445_123L, 30);
        request.setSampleLabel("GET /cart");
        request.setDataType(SampleResult.TEXT);

        List<Map<String, String>> rows = write(transaction, request);

        assertEquals("3000", rows.get(0).get("IdleTime"));
        assertEquals("Users 1-1", rows.get(0).get("threadName"));
        assertEquals("", rows.get(0).get("dataType"));
        assertEquals("", rows.get(0).get("URL"));
        assertEquals("0", rows.get(1).get("IdleTime"));
        assertEquals("text", rows.get(1).get("dataType"));
    }

    /** A script can cut a text in the middle of an emoji. This must not stop the file. */
    @Test
    void writesASampleWithOneHalfOfAnEmoji() throws Exception {
        SampleResult first = new SampleResult(1_770_001_445_123L, 80);
        first.setSampleLabel("GET /cart \uD83D");
        first.setResponseMessage("\uDE00 OK \uD83D\uDE00");
        SampleResult second = new SampleResult(1_770_001_445_123L, 30);
        second.setSampleLabel("GET /health");

        List<Map<String, String>> rows = write(first, second);

        assertEquals("GET /cart ?", rows.get(0).get("label"));
        assertEquals("? OK \uD83D\uDE00", rows.get(0).get("responseMessage"));
        assertEquals("GET /health", rows.get(1).get("label"));
    }

    /** Returns the rows of the file. A value with a comma has a different text here, but it stays one value. */
    private static List<Map<String, String>> write(SampleResult... results) throws IOException {
        ResultsFile file = new ResultsFile();
        try {
            for (SampleResult result : results) {
                file.write(new SampleMapper("generator-1").map(result));
            }
            file.close();
            List<String> lines = Files.readAllLines(file.path, StandardCharsets.UTF_8);
            String[] names = lines.get(0).split(",");
            List<Map<String, String>> rows = new ArrayList<>();
            for (String line : lines.subList(1, lines.size())) {
                String[] values = line.replaceAll("\"[^\"]*\"", "quoted").split(",", -1);
                assertEquals(names.length, values.length, line);
                Map<String, String> row = new HashMap<>();
                for (int i = 0; i < names.length; i++) {
                    row.put(names[i], values[i]);
                }
                rows.add(row);
            }
            return rows;
        } finally {
            Files.deleteIfExists(file.path);
        }
    }
}

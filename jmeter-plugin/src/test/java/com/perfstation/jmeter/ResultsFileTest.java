package com.perfstation.jmeter;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
            assertEquals("timeStamp,elapsed,label,responseCode,responseMessage,threadName,success,failureMessage,"
                    + "bytes,sentBytes,grpThreads,allThreads,URL,Latency,Connect,Hostname\n"
                    + "1770001445123,77,\"GET \"\"cart\"\", all\",,\"first\nsecond\",,true,,"
                    + "512,,,3,http://shop.example.com,,,\n",
                    new String(Files.readAllBytes(file.path), StandardCharsets.UTF_8));
        } finally {
            Files.deleteIfExists(file.path);
        }
    }
}

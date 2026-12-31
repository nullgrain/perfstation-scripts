package com.perfstation.jmeter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.net.URL;
import java.util.Arrays;
import java.util.HashSet;
import org.apache.jmeter.assertions.AssertionResult;
import org.apache.jmeter.samplers.SampleResult;
import org.junit.jupiter.api.Test;

class SampleMapperTest {

    private static final long START = 1_770_001_445_123L;

    private final SampleMapper mapper = new SampleMapper("generator-1");

    private static SampleResult result() {
        SampleResult result = SampleResult.createTestSample(START, START + 87);
        result.setSampleLabel("GET /health");
        result.setSuccessful(true);
        result.setAllThreads(7);
        result.setGroupThreads(3);
        return result;
    }

    @Test
    void mapsAllFields() throws Exception {
        SampleResult result = result();
        result.setSuccessful(false);
        result.setResponseCode("503");
        result.setResponseMessage("Service Unavailable");
        result.setBytes(1200L);
        result.setSentBytes(300);
        result.setLatency(80);
        result.setConnectTime(12);
        result.setThreadName("Users 1-1");
        result.setURL(new URL("https://shop.example.com:8443/health?id=1"));
        AssertionResult assertion = new AssertionResult("code");
        assertion.setFailure(true);
        assertion.setFailureMessage("expected 200");
        result.addAssertionResult(assertion);

        JsonObject json = new Gson().toJsonTree(mapper.map(result)).getAsJsonObject();

        JsonObject expected = new Gson().fromJson("{timestamp:" + result.getTimeStamp() + ",elapsed:87,label:'GET /health',"
                + "success:false,allThreads:7,responseCode:'503',responseMessage:'Service Unavailable',bytes:1200,"
                + "sentBytes:300,grpThreads:3,latency:80,connect:12,hostname:'generator-1',"
                + "sutHostname:'shop.example.com',threadName:'Users 1-1',failureMessage:'expected 200'}",
                JsonObject.class);
        assertEquals(expected.toString(), json.toString());
    }

    @Test
    void omitsUnknownValues() {
        JsonObject json = new Gson().toJsonTree(mapper.map(result())).getAsJsonObject();

        assertEquals(new HashSet<>(Arrays.asList("timestamp", "elapsed", "label", "success", "allThreads", "bytes",
                "sentBytes", "grpThreads", "latency", "connect", "hostname")), json.keySet());
    }

    @Test
    void omitsANumberThatPerfStationCannotStore() {
        SampleResult result = result();
        result.setBytes(Integer.MAX_VALUE + 1L);
        result.setSentBytes(Integer.MAX_VALUE);

        Sample sample = mapper.map(result);

        assertNull(sample.bytes);
        assertEquals(Integer.MAX_VALUE, sample.sentBytes);
    }

    @Test
    void removesTextThatPerfStationCannotStore() {
        SampleResult result = result();
        result.setResponseMessage("a\0b");
        AssertionResult assertion = new AssertionResult("text");
        assertion.setError(true);
        assertion.setFailureMessage(String.join("", java.util.Collections.nCopies(5000, "x")));
        result.addAssertionResult(assertion);

        Sample sample = mapper.map(result);

        assertEquals("ab", sample.responseMessage);
        assertEquals(SampleMapper.MAX_TEXT_LENGTH, sample.failureMessage.length());
    }

    @Test
    void doesNotCutAnEmojiIntoTwoHalves() {
        String text = String.join("", java.util.Collections.nCopies(SampleMapper.MAX_TEXT_LENGTH - 1, "x"));
        SampleResult result = result();
        result.setResponseMessage(text + "\uD83D\uDE00 end");
        assertEquals(text, mapper.map(result).responseMessage);

        result.setResponseMessage(text.substring(1) + "\uD83D\uDE00 end");
        assertEquals(text.substring(1) + "\uD83D\uDE00", mapper.map(result).responseMessage);
    }

    /** The API of PerfStation does not have these fields. */
    @Test
    void doesNotSendTheFieldsOfTheResultsFile() {
        SampleResult result = result();
        result.setDataType(SampleResult.TEXT);
        result.setIdleTime(3_000);
        Sample sample = mapper.map(result);

        assertEquals("text", sample.dataType);
        assertEquals(3_000, sample.idleTime);
        JsonObject json = new Gson().toJsonTree(sample).getAsJsonObject();
        assertEquals(new Gson().toJsonTree(mapper.map(result())).getAsJsonObject().keySet(), json.keySet());
    }

    @Test
    void refusesASampleThatTheListenerRejects() {
        SampleResult withoutLabel = result();
        withoutLabel.setSampleLabel(" ");
        assertNull(mapper.map(withoutLabel));
        withoutLabel.setSampleLabel("\u00a0\u2003\t\ufeff");
        assertNull(mapper.map(withoutLabel));

        SampleResult withWrongTime = SampleResult.createTestSample(START, START + Integer.MAX_VALUE + 1L);
        withWrongTime.setSampleLabel("GET /health");
        assertNull(mapper.map(withWrongTime));
    }

    @Test
    void identifiesTheEngineInADistributedTest() {
        SampleMapper distributed = new SampleMapper(null);
        SampleResult result = result();
        result.setThreadName("10.0.0.5:1099-Users 1-1");
        assertEquals("10.0.0.5:1099", distributed.map(result).hostname);

        for (String engine : new String[] {"10.0.0.5:1099", "10.0.0.5", "agent-1:1099", "[fe80::1]:1099", "[fe80::1]"}) {
            result.setThreadName(engine + "-api:80-Users 1-1");
            assertEquals(engine, distributed.map(result).hostname);
        }
        for (String unknown : new String[] {"Users 1-1", "agent-1-Users 1-1"}) {
            result.setThreadName(unknown);
            assertNull(distributed.map(result).hostname);
        }
    }

    @Test
    void doesNotReadAnEngineFromTheThreadNameOfALocalTest() {
        SampleResult result = result();
        result.setThreadName("api:80-Users 1-1");
        assertEquals("generator-1", mapper.map(result).hostname);
    }
}

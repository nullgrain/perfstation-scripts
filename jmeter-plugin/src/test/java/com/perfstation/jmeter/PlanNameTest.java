package com.perfstation.jmeter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import org.apache.jmeter.services.FileServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PlanNameTest {

    @TempDir
    Path directory;

    @AfterEach
    void stop() {
        FileServer.getFileServer().setScriptName(null);
        FileServer.getFileServer().resetBase();
    }

    private Path plan(String text) throws IOException {
        Path file = directory.resolve("plan.jmx");
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    @Test
    void readsTheNameFromTheFileOfTheTest() throws Exception {
        Path file = plan("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<jmeterTestPlan version=\"1.2\"><hashTree>"
                + "<TestPlan guiclass=\"TestPlanGui\" testname=\"N\u00e1kup &amp; platba\"/></hashTree>");
        FileServer.getFileServer().setBaseForScript(file.toFile());

        assertEquals("N\u00e1kup & platba", PlanName.find());
    }

    @Test
    void findsNoNameWithoutACorrectFile() throws Exception {
        assertNull(PlanName.find());
        assertNull(PlanName.read(plan("no XML")));
        assertNull(PlanName.read(directory.resolve("missing.jmx")));
    }

    /** A test plan can be from a different person. It must not read other files. */
    @Test
    void doesNotReadAnExternalEntity() throws Exception {
        Path secret = Files.write(directory.resolve("secret.txt"), "secret".getBytes(StandardCharsets.UTF_8));
        String name = PlanName.read(plan("<!DOCTYPE a [<!ENTITY e SYSTEM \"" + secret.toUri() + "\">]>"
                + "<jmeterTestPlan>&e;<TestPlan testname=\"Checkout\"/></jmeterTestPlan>"));
        assertTrue(name == null || name.equals("Checkout"), name);
    }

    @Test
    void refusesANameThatCannotBeAScenario() {
        assertNull(PlanName.findProblem("Checkout"));
        assertTrue(PlanName.findProblem("Test Plan").startsWith("The test plan has no name of its own yet."));
        assertTrue(PlanName.findProblem(String.join("", Collections.nCopies(51, "p"))).contains("51 characters"));
    }
}

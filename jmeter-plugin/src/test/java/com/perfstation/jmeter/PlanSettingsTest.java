package com.perfstation.jmeter;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import org.apache.jmeter.config.Arguments;
import org.apache.jmeter.testelement.TestPlan;
import org.apache.jmeter.util.JMeterUtils;
import org.apache.jmeter.visualizers.backend.BackendListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PlanSettingsTest {

    private final TestPlan plan = new TestPlan("Checkout");
    private final BackendListener listener = new BackendListener();

    @BeforeEach
    void start() throws IOException {
        JMeterProperties.reset();
        plan.setUserDefinedVariables(new Arguments());
        listener.setClassname(PerfStationBackendListenerClient.class.getName());
        listener.setArguments(new PerfStationBackendListenerClient().getDefaultParameters());
    }

    @AfterEach
    void stop() throws IOException {
        JMeterProperties.reset();
    }

    private void parameter(String name, String value) {
        listener.getArguments().removeArgument(name);
        listener.getArguments().addArgument(name, value);
    }

    private String parameter(String name) {
        return listener.getArguments().getArgumentsAsMap().get(name);
    }

    private String variable(String name) {
        return plan.getArguments().getArgumentsAsMap().get(name);
    }

    @Test
    void savesTheProjectInThePlan() {
        PlanSettings settings = new PlanSettings(plan, listener);

        assertTrue(settings.set(PluginConfig.PROJECT, "shop"));

        assertEquals("shop", variable(PluginConfig.PROJECT));
        assertEquals("${__P(perfstation.project,${perfstation.project})}", parameter(PluginConfig.PROJECT));
        assertEquals("shop", settings.get(PluginConfig.PROJECT));
        assertFalse(settings.isFixed(PluginConfig.PROJECT));
    }

    @Test
    void savesTheProjectWithoutAListener() {
        PlanSettings settings = new PlanSettings(plan, null);

        assertTrue(settings.set(PluginConfig.PROJECT, "shop"));

        assertEquals("shop", settings.get(PluginConfig.PROJECT));
        assertEquals(SendMode.OFF, settings.sendMode());
    }

    @Test
    void doesNotSaveTheTokenOrTheAddressInThePlan() {
        PlanSettings settings = new PlanSettings(plan, listener);

        assertFalse(settings.set(PluginConfig.API_TOKEN, "at-secret"));
        assertFalse(settings.set(PluginConfig.URL, "https://perfstation.example.com"));

        assertEquals("${__P(perfstation.api.token,)}", parameter(PluginConfig.API_TOKEN));
        assertEquals("${__P(perfstation.url,)}", parameter(PluginConfig.URL));
        assertTrue(plan.getArguments().getArgumentsAsMap().isEmpty());
    }

    @Test
    void savesTheEnvironmentInThePlanAndAcceptsAProperty() {
        PlanSettings settings = new PlanSettings(plan, listener);

        assertTrue(settings.set(PluginConfig.ENVIRONMENT, "staging"));

        assertEquals("staging", variable(PluginConfig.ENVIRONMENT));
        assertEquals("${__P(perfstation.environment,${perfstation.environment})}",
                parameter(PluginConfig.ENVIRONMENT));
        assertEquals("staging", settings.get(PluginConfig.ENVIRONMENT));
        assertFalse(settings.isFixed(PluginConfig.ENVIRONMENT));
    }

    @Test
    void readsTheAddressOfThisComputer() {
        JMeterUtils.setProperty(PluginConfig.URL, "https://perfstation.example.com");
        PlanSettings settings = new PlanSettings(plan, listener);
        settings.set(PluginConfig.URL, "https://perfstation.example.com");

        assertEquals("https://perfstation.example.com", settings.get(PluginConfig.URL));
        assertFalse(settings.isInListener(PluginConfig.URL));
    }

    @Test
    void doesNotAddTheCliPathToTheListener() {
        PlanSettings settings = new PlanSettings(plan, listener);

        assertFalse(settings.set(PluginConfig.CLI_PATH, "/opt/perfstation"));

        assertFalse(listener.getArguments().getArgumentsAsMap().containsKey(PluginConfig.CLI_PATH));
        assertTrue(plan.getArguments().getArgumentsAsMap().isEmpty());
    }

    @Test
    void movesTheProjectOfAnExistingListenerToThePlan() {
        parameter(PluginConfig.PROJECT, "shop");
        PlanSettings settings = new PlanSettings(plan, listener);
        assertEquals("shop", settings.get(PluginConfig.PROJECT));

        settings.set(PluginConfig.PROJECT, "shop");

        assertEquals("shop", variable(PluginConfig.PROJECT));
        assertEquals("${__P(perfstation.project,${perfstation.project})}", parameter(PluginConfig.PROJECT));
    }

    @Test
    void keepsTheAddressOfAnExistingListener() {
        parameter(PluginConfig.URL, "https://old.example.com");
        PlanSettings settings = new PlanSettings(plan, listener);
        assertTrue(settings.isInListener(PluginConfig.URL));

        assertTrue(settings.set(PluginConfig.URL, "https://new.example.com"));

        assertEquals("https://new.example.com", parameter(PluginConfig.URL));
    }

    /** The settings of this computer are for one server. Its token must not go to a different server. */
    @Test
    void doesNotUseTheTokenOfADifferentServer() {
        JMeterUtils.setProperty(PluginConfig.URL, "https://new.example.com");
        JMeterUtils.setProperty(PluginConfig.API_TOKEN, "at-new");
        JMeterUtils.setProperty(PluginConfig.LISTENER_URL, "https://new.example.com:6000");
        JMeterUtils.setProperty(PluginConfig.CLI_PATH, "/opt/perfstation");
        parameter(PluginConfig.URL, "https://old.example.com");
        PlanSettings settings = new PlanSettings(plan, listener);

        for (String name : new String[] {PluginConfig.API_TOKEN, PluginConfig.LISTENER_URL, PluginConfig.CA_CERT}) {
            assertEquals("", settings.get(name), name);
            assertTrue(settings.isInListener(name), name);
        }
        assertEquals("/opt/perfstation", settings.get(PluginConfig.CLI_PATH));
        assertTrue(settings.set(PluginConfig.API_TOKEN, "at-old"));
        assertEquals("at-old", parameter(PluginConfig.API_TOKEN));
        assertEquals("at-new", JMeterUtils.getProperty(PluginConfig.API_TOKEN));
    }

    @Test
    void usesTheTokenOfThisComputerForTheSameServer() {
        JMeterUtils.setProperty(PluginConfig.URL, "https://perfstation.example.com");
        JMeterUtils.setProperty(PluginConfig.API_TOKEN, "at-token");
        parameter(PluginConfig.URL, "https://perfstation.example.com/");
        PlanSettings settings = new PlanSettings(plan, listener);

        assertEquals("at-token", settings.get(PluginConfig.API_TOKEN));
        assertFalse(settings.isInListener(PluginConfig.API_TOKEN));
    }

    /** JMeter replaces the reference with the token of this computer, so the dialog must show it and keep it. */
    @Test
    void keepsTheReferenceToTheTokenOfThisComputer() {
        JMeterUtils.setProperty(PluginConfig.API_TOKEN, "at-token");
        parameter(PluginConfig.URL, "https://old.example.com");
        parameter(PluginConfig.API_TOKEN, "${__P(perfstation.api.token,)}");
        PlanSettings settings = new PlanSettings(plan, listener);
        assertEquals("at-token", settings.get(PluginConfig.API_TOKEN));

        settings.set(PluginConfig.API_TOKEN, "at-token");

        assertEquals("${__P(perfstation.api.token,)}", parameter(PluginConfig.API_TOKEN));
    }

    @Test
    void keepsTheExpressionsOfAnExistingListener() {
        parameter(PluginConfig.PROJECT, "${__P(project)}");
        parameter(PluginConfig.ENVIRONMENT, "${__P(environment,staging)}");
        PlanSettings settings = new PlanSettings(plan, listener);
        assertTrue(settings.isFixed(PluginConfig.PROJECT));

        assertTrue(settings.set(PluginConfig.PROJECT, "shop"));
        assertTrue(settings.set(PluginConfig.ENVIRONMENT, "production"));

        assertEquals("${__P(project)}", parameter(PluginConfig.PROJECT));
        assertEquals("${__P(environment,staging)}", parameter(PluginConfig.ENVIRONMENT));
        assertTrue(plan.getArguments().getArgumentsAsMap().isEmpty());
    }

    @Test
    void removesAnEmptyVariable() {
        plan.getArguments().addArgument("host", "shop.example.com");
        PlanSettings settings = new PlanSettings(plan, listener);
        settings.set(PluginConfig.SCENARIO, "checkout");
        settings.set(PluginConfig.SCENARIO, "");

        assertEquals(1, plan.getArguments().getArgumentCount());
        assertEquals("shop.example.com", variable("host"));
        assertEquals("", settings.get(PluginConfig.SCENARIO));
    }

    @Test
    void savesWhenToSendTheResults() {
        PlanSettings settings = new PlanSettings(plan, listener);
        assertEquals(SendMode.DURING_TEST, settings.sendMode());

        settings.setSendMode(SendMode.AFTER_TEST);
        assertEquals("${__P(perfstation.send,after-test)}", parameter(PluginConfig.SEND));
        assertEquals(SendMode.AFTER_TEST, settings.sendMode());

        listener.setEnabled(false);
        assertEquals(SendMode.OFF, settings.sendMode());
        settings.setSendMode(SendMode.OFF);
        assertEquals("${__P(perfstation.send,after-test)}", parameter(PluginConfig.SEND));
    }

    @Test
    void readsAndKeepsAModeThatSomebodyTyped() {
        listener.getArguments().removeArgument(PluginConfig.SEND);
        listener.getArguments().addArgument(PluginConfig.SEND, "after-test");
        PlanSettings settings = new PlanSettings(plan, listener);
        assertEquals(SendMode.AFTER_TEST, settings.sendMode());

        settings.setSendMode(SendMode.DURING_TEST);
        assertEquals("${__P(perfstation.send,during-test)}", parameter(PluginConfig.SEND));
        assertEquals(SendMode.DURING_TEST, settings.sendMode());

        listener.getArguments().removeArgument(PluginConfig.SEND);
        listener.getArguments().addArgument(PluginConfig.SEND, "${__P(mode,after-test)}");
        settings.setSendMode(SendMode.DURING_TEST);
        assertEquals("${__P(mode,after-test)}", parameter(PluginConfig.SEND));
    }

    /** The plugin cannot know the mode before the test, so it must not show one of the two modes. */
    @Test
    void showsThatTheListenerHasTheModeAsAnExpression() {
        PlanSettings settings = new PlanSettings(plan, listener);
        assertArrayEquals(new SendMode[] {SendMode.OFF, SendMode.DURING_TEST, SendMode.AFTER_TEST},
                settings.sendModes());

        listener.getArguments().removeArgument(PluginConfig.SEND);
        listener.getArguments().addArgument(PluginConfig.SEND, "${__P(mode,after-test)}");
        assertEquals(SendMode.IN_LISTENER, settings.sendMode());
        assertArrayEquals(new SendMode[] {SendMode.OFF, SendMode.IN_LISTENER}, settings.sendModes());
        settings.setSendMode(SendMode.IN_LISTENER);
        assertEquals("${__P(mode,after-test)}", parameter(PluginConfig.SEND));

        listener.setEnabled(false);
        assertEquals(SendMode.OFF, settings.sendMode());
        assertArrayEquals(new SendMode[] {SendMode.OFF, SendMode.IN_LISTENER}, settings.sendModes());
    }

    @Test
    void sendsDuringTheTestWithAListenerOfAnOlderVersion() {
        listener.getArguments().removeArgument(PluginConfig.SEND);
        assertEquals(SendMode.DURING_TEST, new PlanSettings(plan, listener).sendMode());
    }

    @Test
    void findsOnlyThePerfStationListener() {
        assertTrue(PlanSettings.isPerfStation(listener));
        listener.setClassname("org.apache.jmeter.visualizers.backend.influxdb.InfluxdbBackendListenerClient");
        assertFalse(PlanSettings.isPerfStation(listener));
    }
}

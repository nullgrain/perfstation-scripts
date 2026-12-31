package com.perfstation.jmeter;

import java.util.regex.Pattern;
import org.apache.jmeter.config.Argument;
import org.apache.jmeter.config.Arguments;
import org.apache.jmeter.testelement.TestPlan;
import org.apache.jmeter.testelement.property.JMeterProperty;
import org.apache.jmeter.util.JMeterUtils;
import org.apache.jmeter.visualizers.backend.BackendListener;

/**
 * The settings of one test plan. The project, the scenario and the environment are user-defined variables of the test
 * plan. The address and the token are JMeter properties, because they are not a part of the test. The PerfStation
 * listener of the plan points to these values.
 *
 * <p>A listener that somebody filled in without the settings dialog keeps its address, its token and all its
 * expressions, because a pipeline possibly uses them.
 */
final class PlanSettings {

    /** An expression that is not a function, because the names of the JMeter functions start with two underscores. */
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{(?!__)");

    private final TestPlan plan;
    /** Null when the plan has no PerfStation listener. */
    private final BackendListener listener;
    /** The address of the server that somebody typed in the listener. It does not change during {@link #set}. */
    private final String ownAddress;

    PlanSettings(TestPlan plan, BackendListener listener) {
        this.plan = plan;
        this.listener = listener;
        ownAddress = ownListenerValue(PluginConfig.URL);
    }

    static boolean isPerfStation(BackendListener listener) {
        return PerfStationBackendListenerClient.class.getName().equals(listener.getClassname());
    }

    String planName() {
        return plan.getName() == null ? "" : plan.getName().trim();
    }

    SendMode sendMode() {
        if (listener == null || !listener.isEnabled()) {
            return SendMode.OFF;
        }
        if (hasOwnSendExpression()) {
            return SendMode.IN_LISTENER;
        }
        String value = ownListenerValue(PluginConfig.SEND);
        return value.equals(SendMode.AFTER_TEST.value) || value.equals(reference(SendMode.AFTER_TEST))
                ? SendMode.AFTER_TEST : SendMode.DURING_TEST;
    }

    /** The modes that the user can select. The dialog does not change an expression that somebody typed. */
    SendMode[] sendModes() {
        return hasOwnSendExpression() ? new SendMode[] {SendMode.OFF, SendMode.IN_LISTENER}
                : new SendMode[] {SendMode.OFF, SendMode.DURING_TEST, SendMode.AFTER_TEST};
    }

    /** The listener has an expression that is not from the dialog. */
    private boolean hasOwnSendExpression() {
        String value = ownListenerValue(PluginConfig.SEND);
        return isExpression(value) && !value.equals(reference(SendMode.DURING_TEST))
                && !value.equals(reference(SendMode.AFTER_TEST));
    }

    /** Needs a listener, except for {@link SendMode#OFF}. */
    void setSendMode(SendMode mode) {
        if (listener != null && mode != SendMode.OFF && !hasOwnSendExpression()) {
            put(listener.getArguments(), PluginConfig.SEND, reference(mode));
        }
    }

    private static String reference(SendMode mode) {
        return "${__P(" + PluginConfig.SEND + "," + mode.value + ")}";
    }

    String get(String name) {
        String own = ownListenerValue(name);
        if (!own.isEmpty()) {
            return own;
        }
        if (isInPlan(name)) {
            Argument variable = find(plan.getArguments(), name);
            return variable == null ? "" : trimmed(variable.getValue());
        }
        if (isForOtherServer(name)) {
            return "";
        }
        return JMeterUtils.getPropDefault(name, "").trim();
    }

    /** The listener has an expression, for example {@code ${__P(environment,staging)}}. */
    boolean isFixed(String name) {
        return isExpression(ownListenerValue(name));
    }

    /** JMeter does not evaluate an expression in a JMeter property. */
    boolean canBeExpression(String name) {
        return isInPlan(name) || isInListener(name);
    }

    /**
     * JMeter replaces a function in a user-defined variable of the test plan, but not a different variable: the
     * listener gets the text {@code ${name}}.
     */
    boolean hasUnusableVariable(String name, String value) {
        return isInPlan(name) && !isFixed(name) && VARIABLE.matcher(value).find();
    }

    /** The value is in the listener, not on this computer. */
    boolean isInListener(String name) {
        return !isInPlan(name) && (!ownListenerValue(name).isEmpty() || isForOtherServer(name));
    }

    /** With the reference in the listener, JMeter uses the value of this computer for each address. */
    private boolean isForOtherServer(String name) {
        return !UserSettings.isForServer(name, ownAddress) && !listenerValue(name).equals(reference(name));
    }

    /** Changes the test plan. Returns false when the value is not a part of the plan, but a JMeter property. */
    boolean set(String name, String value) {
        if (isFixed(name)) {
            return true;
        }
        if (isInListener(name)) {
            put(listener.getArguments(), name, value);
            return true;
        }
        if (isInPlan(name)) {
            Arguments variables = plan.getArguments();
            if (value.isEmpty()) {
                variables.removeArgument(name);
            } else {
                put(variables, name, value);
            }
        }
        if (listener != null && !PluginConfig.CLI_PATH.equals(name)) {
            put(listener.getArguments(), name, reference(name));
        }
        return isInPlan(name);
    }

    /**
     * The listener reads the value from the place where the dialog saves it. A JMeter property has priority over the
     * test plan, so the same plan can run with other values from the command line.
     */
    static String reference(String name) {
        // Without the comma, JMeter uses "1" for a property that is not set.
        return "${__P(" + name + "," + (isInPlan(name) ? "${" + name + "}" : "") + ")}";
    }

    static boolean isExpression(String value) {
        return value.contains("${");
    }

    static boolean isInPlan(String name) {
        return PluginConfig.PROJECT.equals(name) || PluginConfig.SCENARIO.equals(name)
                || PluginConfig.ENVIRONMENT.equals(name);
    }

    /** The value that somebody typed in the listener, or an empty text. */
    private String ownListenerValue(String name) {
        String value = listenerValue(name);
        return value.equals(reference(name)) ? "" : value;
    }

    private String listenerValue(String name) {
        Argument parameter = listener == null ? null : find(listener.getArguments(), name);
        return parameter == null ? "" : trimmed(parameter.getValue());
    }

    private static void put(Arguments arguments, String name, String value) {
        Argument argument = find(arguments, name);
        if (argument == null) {
            arguments.addArgument(name, value, "=");
        } else {
            argument.setValue(value);
        }
    }

    private static Argument find(Arguments arguments, String name) {
        for (JMeterProperty property : arguments) {
            Argument argument = (Argument) property.getObjectValue();
            if (name.equals(argument.getName())) {
                return argument;
            }
        }
        return null;
    }

    private static String trimmed(String value) {
        return value == null ? "" : value.trim();
    }
}

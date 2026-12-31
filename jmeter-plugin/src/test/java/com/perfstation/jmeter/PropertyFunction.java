package com.perfstation.jmeter;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import org.apache.jmeter.engine.util.CompoundVariable;
import org.apache.jmeter.functions.AbstractFunction;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.samplers.Sampler;
import org.apache.jmeter.util.JMeterUtils;

/** The function {@code __P}. The functions of JMeter are in a library that the plugin does not use. */
public final class PropertyFunction extends AbstractFunction {

    private List<CompoundVariable> parameters = Collections.emptyList();

    @Override
    public String execute(SampleResult result, Sampler sampler) {
        return JMeterUtils.getPropDefault(parameters.get(0).execute(), parameters.get(1).execute());
    }

    @Override
    public void setParameters(Collection<CompoundVariable> values) {
        parameters = new ArrayList<>(values);
    }

    @Override
    public String getReferenceKey() {
        return "__P";
    }

    @Override
    public List<String> getArgumentDesc() {
        return Collections.emptyList();
    }
}

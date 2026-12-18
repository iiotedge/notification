package com.iotmining.services.notification.push.support;

import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.HashMap;
import java.util.Map;

/**
 * Lets the service see the environment variable {@code JWT_SECRET} with a test key, as a deployment sets it, or
 * hides the variable. A JVM cannot change its own environment, so the source of the environment variables is replaced
 * instead.
 */
public final class JwtSecretVariable implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    private final String value;

    /** Sets {@code JWT_SECRET} to {@code value}. */
    public JwtSecretVariable(String value) {
        this.value = value;
    }

    /** Leaves {@code JWT_SECRET} unset, whatever the machine running the tests has. */
    public static JwtSecretVariable absent() {
        return new JwtSecretVariable(null);
    }

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        ConfigurableEnvironment environment = context.getEnvironment();
        Map<String, Object> variables = new HashMap<>(environment.getSystemEnvironment());
        if (value == null) {
            variables.remove("JWT_SECRET");
        } else {
            variables.put("JWT_SECRET", value);
        }
        String name = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
        environment.getPropertySources().replace(name, new SystemEnvironmentPropertySource(name, variables));
    }
}

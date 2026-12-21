package io.github.valossa515.spring_courier.config;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;

import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Guards the library artifact against shipping Spring Boot config files.
 *
 * <p>A root {@code application.properties} inside the jar is loaded by every
 * consuming application as if it were its own, so a stray
 * {@code spring.application.name=spring-courier} renamed the consumer's
 * application in its logs and overrode its own {@code application.yml}.
 * Library defaults belong in {@code CourierProperties}, not in these files.
 */
class LibraryResourcesTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "application.properties",
        "application.yml",
        "application.yaml",
        "config/application.properties",
        "config/application.yml",
        "config/application.yaml"
    })
    void libraryDoesNotShipApplicationConfig(String resource) throws IOException {
        URL libraryRoot = CourierAutoConfiguration.class
                .getProtectionDomain().getCodeSource().getLocation();

        // Parent null: look only inside the library's own classes, not the test classpath.
        try (URLClassLoader libraryOnly = new URLClassLoader(new URL[] {libraryRoot}, null)) {
            assertNull(libraryOnly.getResource(resource),
                    resource + " must not be packaged in the library: consuming apps would load it as their own");
        }
    }
}

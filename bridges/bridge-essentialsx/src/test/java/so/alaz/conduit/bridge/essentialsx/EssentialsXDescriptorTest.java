package so.alaz.conduit.bridge.essentialsx;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the platform claims of the EssentialsX bridge descriptor. EssentialsX
 * 2.21.2 does not declare Folia support, and the bridge requires it. The bridge
 * joins the classpath of Conduit, so it links against the API that Conduit
 * ships.
 */
class EssentialsXDescriptorTest {

    @Test
    void descriptor_does_not_declare_folia_support() throws IOException {
        assertThat(descriptorLines("folia-supported:")).containsExactly("folia-supported: false");
    }

    @Test
    void descriptor_joins_the_classpath_of_conduit() throws IOException {
        assertThat(descriptorLines("join-classpath:")).containsExactly("join-classpath: true");
    }

    private String[] descriptorLines(String key) throws IOException {
        String descriptor;
        try (InputStream in = getClass().getResourceAsStream("/paper-plugin.yml")) {
            assertThat(in).as("paper-plugin.yml on the classpath").isNotNull();
            descriptor = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        return descriptor.lines().map(String::strip).filter(line -> line.startsWith(key)).toArray(String[]::new);
    }
}

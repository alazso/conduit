package so.alaz.conduit.core;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class MetricsDefaultTest {

    @Test
    void code_default_matches_the_shipped_config() throws IOException {
        YamlConfiguration shipped;
        try (InputStream in = MetricsDefaultTest.class.getResourceAsStream("/config.yml")) {
            assertThat(in).as("config.yml on the classpath").isNotNull();
            try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                shipped = YamlConfiguration.loadConfiguration(reader);
            }
        }

        assertThat(shipped.isBoolean("metrics.enabled")).isTrue();
        assertThat(shipped.getBoolean("metrics.enabled")).isEqualTo(ConduitPlugin.METRICS_DEFAULT);
    }
}

package so.alaz.conduit.api;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ConduitVersionTest {

    @Test
    void runtimeApiVersion_returns_1_1() {
        assertThat(Conduit.runtimeApiVersion()).isEqualTo("1.1");
        assertThat(Conduit.API_VERSION).isEqualTo("1.1");
    }
}

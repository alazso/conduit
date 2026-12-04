package so.alaz.conduit.api.capability;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CapabilityTest {

    @Test
    void enum_has_exactly_the_four_1_1_constants() {
        assertThat(Capability.values()).containsExactly(
                Capability.ECONOMY_OFFLINE_PLAYERS,
                Capability.ECONOMY_FRACTIONAL_BALANCES,
                Capability.ECONOMY_PREFLIGHT,
                Capability.ECONOMY_ATOMIC_TRANSFER);
    }
}

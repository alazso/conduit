package so.alaz.conduit.core;

import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.Conduit;
import so.alaz.taffy.test.ApiRules;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Checks that every public or protected signature of the published
 * {@code conduit-api} names only API, JDK, Paper, Adventure and annotation
 * types, so no Taffy or other third-party type crosses the Conduit boundary.
 */
class ApiSurfaceRulesTest {

    private static final ApiRules API_RULES = ApiRules.of("so.alaz.conduit.api", List.of(
            "so.alaz.conduit.api.", "java.", "org.bukkit.", "net.kyori.", "org.jetbrains.annotations."));

    @Test
    void api_signatures_name_only_api_java_and_paper_types() throws Exception {
        assertThat(API_RULES.classesOf(Conduit.class)).isNotEmpty();
        assertThat(API_RULES.signatureViolationsOf(Conduit.class)).isEmpty();
    }
}

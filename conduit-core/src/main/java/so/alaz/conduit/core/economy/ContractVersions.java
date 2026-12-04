package so.alaz.conduit.core.economy;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

/**
 * Compares Conduit contract versions written {@code major.minor}, with an
 * optional patch component that is ignored.
 */
@ApiStatus.Internal
public final class ContractVersions {

    private ContractVersions() {
    }

    /**
     * @param required  the version a provider requires
     * @param available the version on offer
     * @return {@code true} if {@code required} is not newer than
     *         {@code available} by major and minor
     * @throws IllegalArgumentException if either version cannot be parsed
     */
    public static boolean satisfied(@NotNull String required, @NotNull String available) {
        int[] req = parseMajorMinor(required);
        int[] cur = parseMajorMinor(available);
        if (req[0] != cur[0]) {
            return req[0] < cur[0];
        }
        return req[1] <= cur[1];
    }

    private static int[] parseMajorMinor(String version) {
        String[] parts = version.trim().split("\\.");
        try {
            int major = parts.length > 0 && !parts[0].isEmpty() ? Integer.parseInt(parts[0]) : 0;
            int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            return new int[]{major, minor};
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Unparseable API version: " + version, e);
        }
    }
}
